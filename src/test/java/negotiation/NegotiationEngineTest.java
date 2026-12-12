package negotiation;

import agents.AgentRegistry;
import agents.ArchitectAgent;
import com.fasterxml.jackson.databind.node.ObjectNode;
import domain.Action;
import domain.AgentEvent;
import domain.Agent;
import domain.EventType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import runtime.SdlcWorkflow;
import state.InMemoryEventStore;
import state.StateManager;

import static negotiation.ConflictResolver.Cause.*;
import static decision.DecisionStatus.*;
import static negotiation.NegotiationMessageType.*;
import static negotiation.NegotiationSession.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class NegotiationEngineTest {
    private static final String TASK = "invoice";
    private static final Instant START = Instant.parse("2026-12-12T07:00:00Z");
    private final InMemoryEventStore store = new InMemoryEventStore();
    private final AgentRegistry agents = AgentRegistry.standard();
    private final Agent architect = agents.forAction(Action.DESIGN);
    private final Agent developer = agents.forAction(Action.IMPLEMENT);
    private final Agent tester = agents.forAction(Action.TEST);
    private final Agent owner = agents.forAction(Action.DEFINE_REQUIREMENT);
    private final SdlcWorkflow workflow = new SdlcWorkflow(store, agents, 2);
    private final NegotiationEngine engine = workflow.negotiations();
    private final UUID id = UUID.randomUUID();
    private final UUID decision = UUID.randomUUID();

    @BeforeEach
    void createTask() {
        workflow.create(TASK, 90, 10, true);
    }

    @Test
    void negotiationSurvivesReplayWithoutChangingAgentInputsOrPendingWork() {
        var pending = workflow.step(TASK);
        var proposal = message(architect, PROPOSAL, 1, "Use integer addition");
        engine.submit(TASK, architect, proposal);
        engine.submit(TASK, tester, message(tester, OBJECTION, 1, "Overflow is possible"));
        engine.submit(TASK, tester, message(tester, EVIDENCE, 1, "Overflow test fails", "test:overflow"));
        engine.submit(TASK, developer, message(developer, COUNTER_PROPOSAL, 2, "Use checked addition"));
        var fresh = new SdlcWorkflow(store, agents, 2);
        var accepted = fresh.negotiations().submit(TASK, architect, message(architect, ACCEPTANCE, 2, "Agreed"));
        assertEquals(ACCEPTED, accepted.status());
        assertEquals(UNVERIFIED, accepted.decisionValidity());
        assertFalse(accepted.canReuseDecision());
        assertEquals(5, accepted.messages().size());
        assertEquals(accepted, engine.session(TASK, id));
        assertThrows(UnsupportedOperationException.class, () -> accepted.messages().clear());
        assertThrows(IllegalStateException.class, () -> engine.submit(TASK, owner, message(owner, ESCALATION, 2, "Late")));
        var after = fresh.load(TASK);
        assertEquals(pending.sharedContext(), after.sharedContext());
        assertEquals(pending.resources(), after.resources());
        assertEquals(pending.lastEvent(), after.lastEvent());
        assertEquals(pending.agentState().version() + 5, after.agentState().version());
        assertEquals(EventType.TEST_PASSED, fresh.run(TASK).lastEvent().type());
    }

    @Test
    void legacyAcceptedEventsWithoutSnapshotFieldsAreUnverified() {
        engine.submit(TASK, architect, message(architect, PROPOSAL, 1, "Original"));
        engine.submit(TASK, tester, message(tester, ACCEPTANCE, 1, "Reviewed"));
        var legacy = new InMemoryEventStore();
        for (var event : store.getEvents(TASK)) {
            var data = (ObjectNode) event.payload();
            data.remove("decisionSnapshot");
            legacy.append(new AgentEvent(event.eventId(), event.taskId(), event.sequence(), event.type(),
                    event.schemaVersion(), event.occurredAt(), data));
        }
        var restored = new NegotiationEngine(legacy, agents).session(TASK, id);
        assertEquals(ACCEPTED, restored.status());
        assertEquals(UNVERIFIED, restored.decisionValidity());
        assertFalse(restored.canReuseDecision());
    }

    @Test
    void counterProposalInheritsDependenciesUnlessExplicitlyRefreshed() {
        var proposal = message(architect, PROPOSAL, 1, "Original");
        var opening = engine.submit(workflow.load(TASK), architect, proposal, Set.of("first"));
        engine.submit(TASK, tester, message(tester, COUNTER_PROPOSAL, 2, "Revised"));
        var accepted = engine.submit(TASK, architect, message(architect, ACCEPTANCE, 2, "Agreed"));
        assertEquals(opening.decisionSnapshot(), accepted.decisionSnapshot());
        assertEquals(VALID, accepted.decisionValidity());
        new StateManager(store).updateResources(workflow.load(TASK), Map.of("first", 92));
        assertEquals(INVALIDATED, engine.decisionValidity(TASK, decision));
    }

    @Test
    void acceptedHistorySurvivesInvalidationAndRestoringOldContent() {
        var states = new StateManager(store);
        var original = workflow.load(TASK);
        var proposal = message(architect, PROPOSAL, 1, "Use both line items");
        var opening = engine.submit(original, architect, proposal, Set.of("first", "second"));
        assertEquals(NOT_APPLICABLE, opening.decisionValidity());
        assertEquals(opening, engine.submit(workflow.load(TASK), architect, proposal, Set.of("second", "first")));
        assertThrows(IllegalArgumentException.class, () -> engine.submit(original, architect, proposal, Set.of("first")));
        var vote = message(tester, ACCEPTANCE, 1, "Both are covered");
        var accepted = engine.submit(TASK, tester, vote);
        assertTrue(accepted.canReuseDecision());
        assertEquals(VALID, engine.decisionValidity(TASK, decision));

        states.updateResources(workflow.load(TASK), Map.of("frontend", "changed", "first", 90));
        assertEquals(accepted, engine.session(TASK, id));
        states.updateResources(workflow.load(TASK), Map.of("first", 95));
        var invalid = engine.session(TASK, id);
        assertEquals(ACCEPTED, invalid.status());
        assertEquals(INVALIDATED, invalid.decisionValidity());
        assertFalse(invalid.canReuseDecision());
        assertEquals(List.of("first"), invalid.changedResources());
        assertEquals(accepted.messages(), invalid.messages());
        assertEquals(accepted.tokensUsed(), invalid.tokensUsed());
        assertEquals(accepted.decisionSnapshot(), invalid.decisionSnapshot());

        states.updateResources(workflow.load(TASK), Map.of("first", 90));
        var beforeReads = store.getEvents(TASK);
        var restarted = new NegotiationEngine(store, agents);
        assertEquals(INVALIDATED, restarted.decisionValidity(TASK, decision));
        assertEquals(invalid, restarted.submit(TASK, tester, vote));
        assertEquals(beforeReads, store.getEvents(TASK));
        workflow.create("unrelated", 90, 10, false);
        assertThrows(IllegalArgumentException.class, () -> engine.decisionValidity("unrelated", decision));
    }

    @Test
    void changedInputsRequireAFreshCounterProposalBeforeVoting() {
        var opening = message(architect, PROPOSAL, 1, "Original calculation");
        engine.submit(workflow.load(TASK), architect, opening, Set.of("first"));
        new StateManager(store).updateResources(workflow.load(TASK), Map.of("first", 91));
        var current = workflow.load(TASK);
        var approval = message(tester, ACCEPTANCE, 1, "Too late");
        assertThrows(IllegalStateException.class, () -> engine.submit(TASK, tester, approval));
        var revised = message(developer, COUNTER_PROPOSAL, 2, "Include the new price");
        assertThrows(IllegalStateException.class, () -> engine.submit(TASK, developer, revised));
        assertThrows(IllegalArgumentException.class, () -> engine.submit(current, developer, revised, Set.of("second")));
        var second = engine.submit(current, developer, revised, Set.of("first", "second"));
        assertTrue(second.changedResources().isEmpty());
        assertEquals(2, second.messages().size());
        var accepted = engine.submit(TASK, tester, message(tester, ACCEPTANCE, 2, "Now correct"));
        assertEquals(VALID, accepted.decisionValidity());
        assertEquals(revised.messageId(), accepted.decisionSnapshot().contextId());
        new StateManager(store).updateResources(workflow.load(TASK), Map.of("second", 20));
        assertEquals(List.of("second"), engine.session(TASK, id).changedResources());
    }

    @Test
    void invalidDeclarationsAndStaleProposalsNeverReachTheLog() {
        var proposal = message(architect, PROPOSAL, 1, "Use the original input");
        var state = workflow.load(TASK);
        assertThrows(IllegalArgumentException.class, () -> engine.submit(state, architect, proposal, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> engine.submit(state, architect, proposal, Set.of("missing")));
        assertThrows(SecurityException.class, () -> engine.submit(state, developer, proposal, Set.of("first")));
        new StateManager(store).updateResources(state, Map.of("first", 95));
        assertThrows(IllegalStateException.class, () -> engine.submit(state, architect, proposal, Set.of("first")));
        assertEquals(2, store.getEvents(TASK).size());
        var fresh = workflow.load(TASK);
        engine.submit(fresh, architect, proposal, Set.of("first"));
        var vote = message(tester, ACCEPTANCE, 1, "Approval");
        assertThrows(IllegalArgumentException.class, () -> engine.submit(fresh, tester, vote, Set.of("second")));
    }

    @Test
    void concurrentChangeBetweenVoteAndCommitCannotCertifyAStaleProposal() {
        engine.submit(workflow.load(TASK), architect, message(architect, PROPOSAL, 1, "Check the amount"), Set.of("first"));
        ConsensusStrategy racingConsensus = votes -> {
            new StateManager(store).updateResources(workflow.load(TASK), Map.of("first", 100));
            return true;
        };
        var contender = new NegotiationEngine(store, agents, NegotiationBudget.DEFAULT, racingConsensus,
                (agent, msg) -> true, (session, cause) -> ESCALATED, msg -> 1, Clock.systemUTC());
        var vote = message(tester, ACCEPTANCE, 1, "Looks correct");
        assertThrows(IllegalStateException.class, () -> contender.submit(TASK, tester, vote));
        var current = engine.session(TASK, id);
        assertEquals(OPEN, current.status());
        assertEquals(1, current.messages().size());
        assertEquals(List.of("first"), current.changedResources());
        assertEquals(3, store.getEvents(TASK).size());
    }

    @Test
    void idempotentRetriesCannotChangeContentOrReopenADecision() {
        var proposal = message(architect, PROPOSAL, 1, "Use checked addition");
        var first = engine.submit(TASK, architect, proposal);
        assertEquals(first, engine.submit(TASK, architect, proposal));
        var forged = new NegotiationMessage(proposal.messageId(), id, architect.getName(), decision,
                PROPOSAL, "Different", List.of(), 1, proposal.createdAt());
        assertThrows(IllegalArgumentException.class, () -> engine.submit(TASK, architect, forged));
        var rejection = message(owner, REJECTION, 1, "Does not meet requirements");
        var closed = engine.submit(TASK, owner, rejection);
        assertEquals(REJECTED, closed.status());
        assertEquals(NOT_APPLICABLE, closed.decisionValidity());
        assertEquals(closed, engine.submit(TASK, owner, rejection));
        assertEquals(closed, engine.submit(TASK, architect, proposal));
        var restart = new NegotiationMessage(UUID.randomUUID(), UUID.randomUUID(), architect.getName(),
                decision, PROPOSAL, "Try again", List.of(), 1, START);
        assertThrows(IllegalStateException.class, () -> engine.submit(TASK, architect, restart));
        assertEquals(3, store.getEvents(TASK).size());
    }

    @Test
    void enforcesSenderBindingAuthorityAndDistinctVotesPerRound() {
        var custom = new NegotiationEngine(store, agents, NegotiationBudget.DEFAULT,
                ConsensusStrategy.approvals(2), (sender, message) -> sender != developer,
                (session, cause) -> ESCALATED, message -> 1, Clock.systemUTC());
        var proposal = message(architect, PROPOSAL, 1, "Add both items");
        assertThrows(SecurityException.class, () -> custom.submit(TASK, tester, proposal));
        assertThrows(SecurityException.class, () -> custom.submit(TASK, new ArchitectAgent(), proposal));
        custom.submit(TASK, architect, proposal);
        assertThrows(SecurityException.class, () -> custom.submit(TASK, developer,
                message(developer, ACCEPTANCE, 1, "I approve")));
        assertThrows(IllegalArgumentException.class, () -> custom.submit(TASK, architect,
                message(architect, ACCEPTANCE, 1, "Self approval")));
        assertEquals(OPEN, custom.submit(TASK, owner, message(owner, ACCEPTANCE, 1, "Matches the goal")).status());
        assertThrows(IllegalArgumentException.class, () -> custom.submit(TASK, owner,
                message(owner, ACCEPTANCE, 1, "Second vote")));
        assertEquals(ACCEPTED, custom.submit(TASK, tester, message(tester, ACCEPTANCE, 1, "Tests pass")).status());
        assertEquals(3, custom.session(TASK, id).tokensUsed());
    }

    @Test
    void rejectsOutOfOrderMessagesRepeatedArgumentsAndRecycledEvidence() {
        assertThrows(IllegalArgumentException.class, () -> engine.submit(TASK, owner,
                message(owner, ACCEPTANCE, 1, "No proposal")));
        engine.submit(TASK, architect, message(architect, PROPOSAL, 1, "Check overflow", "spec:12"));
        assertThrows(IllegalArgumentException.class, () -> engine.submit(TASK, developer,
                message(developer, COUNTER_PROPOSAL, 3, "Skip a round")));
        assertThrows(IllegalArgumentException.class, () -> engine.submit(TASK, developer,
                message(developer, OBJECTION, 1, "   CHECK  overflow ")));
        assertThrows(IllegalArgumentException.class, () -> engine.submit(TASK, tester,
                message(tester, EVIDENCE, 1, "Existing reference", "spec:12")));
        assertThrows(IllegalArgumentException.class, () -> engine.submit(TASK, owner,
                new NegotiationMessage(UUID.randomUUID(), id, owner.getName(), UUID.randomUUID(),
                        REJECTION, "Wrong decision", List.of(), 1, START)));
        assertEquals(ESCALATED, engine.submit(TASK, owner, message(owner, ESCALATION, 1, "Needs review")).status());
        assertEquals(3, store.getEvents(TASK).size());
    }

    @Test
    void deadlineUsesPersistedStartAndBudgetEvenAfterRestart() {
        var limits = new NegotiationBudget(2, 10, Duration.ofSeconds(5));
        var first = configured(limits, START).submit(TASK, architect, message(architect, PROPOSAL, 1, "Add items"));
        assertEquals(START, first.startedAt());
        assertEquals(OPEN, configured(NegotiationBudget.DEFAULT, START.plusSeconds(4)).session(TASK, id).status());
        var restarted = configured(NegotiationBudget.DEFAULT, START.plusSeconds(5));
        var result = restarted.submit(TASK, tester, message(tester, ACCEPTANCE, 1, "Too late"));
        assertEquals(ESCALATED, result.status());
        assertEquals(TIMEOUT, result.cause());
        assertEquals(limits, result.budget());
        assertEquals(1, result.messages().size());
        assertEquals(result, restarted.session(TASK, id));
        assertEquals(EventType.NEGOTIATION_CLOSED, store.getEvents(TASK).getLast().type());
        assertEquals(3, store.getEvents(TASK).size());
    }

    @Test
    void sweepClosesIdleSessionsOnceAndLeavesAnActiveSessionOpen() {
        var limits = new NegotiationBudget(2, 10, Duration.ofSeconds(5));
        configured(limits, START).submit(TASK, architect, message(architect, PROPOSAL, 1, "Original"));
        var later = configured(limits, START.plusSeconds(6));
        var activeId = UUID.randomUUID();
        later.submit(TASK, owner, new NegotiationMessage(UUID.randomUUID(), activeId, owner.getName(),
                UUID.randomUUID(), PROPOSAL, "Another decision", List.of(), 1, START));
        later.expireDue(TASK);
        later.expireDue(TASK);
        assertEquals(4, store.getEvents(TASK).size());
        assertEquals(TIMEOUT, later.session(TASK, id).cause());
        assertEquals(OPEN, later.session(TASK, activeId).status());
    }

    @Test
    void roundOverflowEscalatesWithoutPersistingTheCounterProposal() {
        var limited = configured(new NegotiationBudget(1, 10, Duration.ofSeconds(5)), START);
        limited.submit(TASK, architect, message(architect, PROPOSAL, 1, "Original"));
        var result = limited.submit(TASK, tester, message(tester, COUNTER_PROPOSAL, 2, "Replacement"));
        assertEquals(ROUND_LIMIT, result.cause());
        assertEquals(1, result.round());
        assertEquals(1, result.messages().size());
        assertEquals(ESCALATED, result.status());
    }

    @Test
    void tokenOverflowNeverStoresOverBudgetContent() {
        var limited = configured(new NegotiationBudget(3, 3, Duration.ofSeconds(5)), START);
        limited.submit(TASK, architect, message(architect, PROPOSAL, 1, "Original"));
        var result = limited.submit(TASK, tester, message(tester, EVIDENCE, 1, "Over budget", "spec:3"));
        assertEquals(TOKEN_LIMIT, result.cause());
        assertEquals(2, result.tokensUsed());
        assertEquals(1, result.messages().size());
        assertEquals(result, limited.session(TASK, id));
    }

    @Test
    void hittingTheExactTokenLimitCommitsTheFinalMessageAndResolutionAtomically() {
        var limited = configured(new NegotiationBudget(3, 2, Duration.ofSeconds(5)), START);
        var proposal = message(architect, PROPOSAL, 1, "Original");
        var result = limited.submit(TASK, architect, proposal);
        assertEquals(TOKEN_LIMIT, result.cause());
        assertEquals(ESCALATED, result.status());
        assertEquals(result, limited.submit(TASK, architect, proposal));
        assertEquals(2, store.getEvents(TASK).size());
    }

    @Test
    void validatesLimitsAndDefensivelyCopiesEvidence() {
        assertThrows(IllegalArgumentException.class, () -> new NegotiationBudget(0, 1, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new NegotiationBudget(1, -1, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new NegotiationBudget(1, 1, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> message(architect, EVIDENCE, 1, "Missing reference"));
        assertThrows(IllegalArgumentException.class, () -> message(architect, PROPOSAL, 1, "x".repeat(2049)));
        var refs = new ArrayList<>(List.of("test:1"));
        var evidence = new NegotiationMessage(UUID.randomUUID(), id, tester.getName(), decision,
                EVIDENCE, "Test result", refs, 1, START);
        refs.clear();
        assertEquals(List.of("test:1"), evidence.evidenceReferences());
    }

    private NegotiationEngine configured(NegotiationBudget budget, Instant now) {
        return new NegotiationEngine(store, agents, budget, ConsensusStrategy.approvals(1),
                (sender, message) -> true, (session, cause) -> ESCALATED, message -> 2,
                Clock.fixed(now, ZoneOffset.UTC));
    }

    private NegotiationMessage message(Agent agent, NegotiationMessageType type, int round, String text,
                                       String... evidence) {
        return new NegotiationMessage(UUID.randomUUID(), id, agent.getName(), decision, type,
                text, List.of(evidence), round, START.plus(Duration.ofDays(365)));
    }
}
