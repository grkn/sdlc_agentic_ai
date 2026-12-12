package negotiation;

import agents.AgentRegistry;
import agents.ProductOwnerAgent;
import domain.AgentContext;
import domain.AgentResult;
import domain.ContextAwareAgent;
import decision.AgentDecision;
import decision.DecisionDependency;
import decision.DecisionDependencyGraph;
import decision.DecisionProvenance;
import decision.DependencyType;
import domain.ContextDependency;
import domain.Action;
import domain.Agent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import runtime.SdlcWorkflow;
import state.InMemoryEventStore;
import state.StateManager;

import static decision.DecisionDependencyGraph.key;
import static decision.DecisionStatus.*;
import static negotiation.NegotiationMessageType.*;
import static org.junit.jupiter.api.Assertions.*;

class DecisionGraphTest {
    private final InMemoryEventStore store = new InMemoryEventStore();
    private final AgentRegistry agents = AgentRegistry.standard();
    private final SdlcWorkflow workflow = new SdlcWorkflow(store, agents, 2);
    private final NegotiationEngine engine = workflow.negotiations();
    private final StateManager states = new StateManager(store);
    private final Agent author = agents.forAction(Action.DESIGN);
    private final Agent voter = agents.forAction(Action.TEST);
    private final Agent other = agents.forAction(Action.IMPLEMENT);
    private static final String TASK = "graph";

    @BeforeEach
    void setup() {
        workflow.create(TASK, 90, 10, false);
        update("contract", "v1");
    }

    @Test
    void visitedSetTerminatesCyclicTraversalAndDeduplicatesReachableNodes() {
        var a = UUID.randomUUID();
        var b = UUID.randomUUID();
        var task = UUID.randomUUID();
        var graph = new DecisionDependencyGraph(List.of(
                new AgentDecision(a, new ContextDependency(key(a), 1, "a"), List.of(
                        new DecisionDependency(a, "contract", DependencyType.DATA, 1, null),
                        new DecisionDependency(a, key(b), DependencyType.HARD, 1, "b")), DecisionProvenance.accepted(a, UUID.randomUUID(), null, List.of(), null, Instant.now()),
                        task, UUID.randomUUID(), Set.of("Architect"), null),
                new AgentDecision(b, new ContextDependency(key(b), 1, "b"), List.of(
                        new DecisionDependency(b, key(a), DependencyType.HARD, 1, "a")), DecisionProvenance.accepted(b, UUID.randomUUID(), null, List.of(), null, Instant.now()),
                        task, UUID.randomUUID(), Set.of("Architect"), null)));
        assertEquals(Set.of(a, b), graph.findAffectedDecisions("contract"));
        assertTrue(graph.findAffectedDecisions("unknown").isEmpty());
    }

    @Test
    void resourceChangesCarrySourceVersionsAndIgnoreIdenticalWrites() {
        var root = accept("contract");
        var child = accept(key(root));
        update("contract", "v2");
        var write = store.getEvents(TASK).getLast();
        update("contract", "v2");
        var change = states.resourceChanges(TASK).getLast();
        assertEquals(write.eventId(), change.eventId());
        assertEquals(write.occurredAt(), change.occurredAt());
        assertEquals(1, change.previousVersion());
        assertEquals(2, change.currentVersion());
        assertEquals(Set.of(root, child), engine.impactAnalyzer(TASK).findAffectedDecisions(change));
    }

    @Test
    void separatesDirectTransitiveAndUnrelatedImpactAcrossReplay() {
        var root = accept("contract");
        var middle = accept(key(root));
        var leaf = accept(key(middle));
        var sibling = accept("second");
        var both = accept("contract", key(leaf));
        var graph = engine.graph(TASK);
        var impact = graph.analyze("contract");
        assertEquals(Set.of(root, both), impact.direct());
        assertEquals(Set.of(middle, leaf), impact.indirect());
        assertEquals(Set.of(middle), graph.require(leaf).parents());
        update("contract", "v2");
        var fresh = new NegotiationEngine(store, agents);
        assertEquals(INVALIDATED, fresh.decisionValidity(TASK, root));
        assertEquals(STALE, fresh.decisionValidity(TASK, middle));
        assertEquals(STALE, fresh.decisionValidity(TASK, leaf));
        assertEquals(INVALIDATED, fresh.decisionValidity(TASK, both));
        assertEquals(VALID, fresh.decisionValidity(TASK, sibling));
        assertThrows(IllegalStateException.class, () -> accept(key(leaf)));
        assertThrows(IllegalArgumentException.class, () -> accept(key(UUID.randomUUID())));
        assertThrows(IllegalArgumentException.class, () -> update(key(root), "spoof"));
    }

    @Test
    void multipleRootsArePinnedAndIndependentlyChecked() {
        var first = accept("contract");
        var second = accept("first");
        workflow.executionGuard().bindAll(TASK, Action.DEFINE_REQUIREMENT, List.of(first, second));
        var id = workflow.step(TASK).lastEvent().eventId();
        workflow.step(TASK);
        assertEquals(Set.of(first,second), workflow.executions().reservation(id).decisionVersions().keySet());
        assertThrows(IllegalArgumentException.class, () -> workflow.executionGuard().bind(TASK,Action.DEFINE_REQUIREMENT,first));
        states.updateResources(workflow.load(TASK), Map.of("first", 91));
        assertEquals(execution.StopOutcome.INVALID, workflow.executions().revalidate(id));
    }

    @Test
    void replacementRetainsExplicitDependencyTypes() {
        var first = proposal();
        var types = Map.of("contract", DependencyType.SEMANTIC, "first", DependencyType.SOFT,
                "second", DependencyType.PROVENANCE);
        engine.submit(workflow.load(TASK), author, first, types);
        engine.submit(TASK, voter, vote(first, voter));
        update("contract", "v2");
        var next = replace(first.decisionId());
        var decision = engine.graph(TASK).require(next);
        assertEquals(3, decision.dependencies().size());
        decision.dependencies().forEach(dep -> assertEquals(types.get(dep.dependencyId()), dep.dependencyType()));
        assertEquals(first.decisionId(), decision.replaces());
    }

    @Test
    void pendingActionWaitsForSelectiveReplacementAndExplicitRebinding() {
        var parent = accept("contract");
        var child = accept(key(parent));
        workflow.executionGuard().bind(TASK, Action.DEFINE_REQUIREMENT, child);
        var pending = workflow.step(TASK);
        update("contract", "v2");
        var restarted = new SdlcWorkflow(store, agents, 2);
        var before = store.getEvents(TASK);
        assertThrows(IllegalStateException.class, () -> restarted.step(TASK));
        assertEquals(before, store.getEvents(TASK));
        assertThrows(IllegalStateException.class, () -> engine.planRenegotiation(TASK, child));
        var plan = engine.planRenegotiation(TASK, parent);
        assertEquals(Set.of(author.getName(), voter.getName()), plan.participants());
        var replacement = replace(parent);
        assertEquals(Set.of(key(replacement)), engine.planRenegotiation(TASK, child).inputs());
        var newChild = replace(child);
        assertEquals(SUPERSEDED, engine.decisionValidity(TASK, child));
        assertEquals(VALID, engine.decisionValidity(TASK, newChild));
        assertThrows(IllegalStateException.class, () -> restarted.step(TASK));
        assertThrows(IllegalArgumentException.class,
                () -> restarted.executionGuard().bind(TASK, Action.DEFINE_REQUIREMENT, replacement));
        restarted.executionGuard().bind(TASK, Action.DEFINE_REQUIREMENT, newChild);
        assertEquals(pending.lastEvent(), restarted.load(TASK).lastEvent());
        assertEquals(domain.TaskStatus.COMPLETED, restarted.run(TASK).agentState().status());
    }

    @Test
    void invalidationWhileVotingPreventsApprovalAndBlocksOnlyTheBoundAction() {
        var parent = accept("contract");
        workflow.executionGuard().bind(TASK, Action.DESIGN, parent);
        var proposal = proposal();
        engine.submit(workflow.load(TASK), author, proposal, Set.of(key(parent)));
        update("contract", "v2");
        assertThrows(IllegalStateException.class, () -> engine.submit(TASK, voter, vote(proposal, voter)));
        workflow.step(TASK);
        workflow.step(TASK);
        assertThrows(IllegalStateException.class, () -> workflow.step(TASK));
        assertEquals(domain.TaskStatus.REQUIREMENTS_READY, workflow.load(TASK).agentState().status());
    }

    @Test
    void invalidationDuringExecutionPreventsTheResultFromBeingCommitted() {
        var root = accept("contract");
        workflow.executionGuard().bind(TASK, Action.DEFINE_REQUIREMENT, root);
        var pending = workflow.step(TASK);
        var owner = new ProductOwnerAgent();
        ContextAwareAgent racingOwner = new ContextAwareAgent() {
            public String getName() { return owner.getName(); }
            public Set<String> dependencies(Action action) { return owner.dependencies(action); }
            public AgentResult execute(AgentContext context) {
                var result = owner.execute(context);
                update("contract", "v2");
                return result;
            }
        };
        var worker = new SdlcWorkflow(store, new AgentRegistry(racingOwner, author, voter, other), 2);
        assertThrows(IllegalStateException.class, () -> worker.step(TASK));
        var latest = worker.load(TASK);
        assertEquals(pending.lastEvent(), latest.lastEvent());
        assertFalse(latest.sharedContext().containsKey("expected"));
        assertEquals(INVALIDATED, engine.decisionValidity(TASK, root));
    }

    private UUID accept(String... inputs) {
        var proposal = proposal();
        engine.submit(workflow.load(TASK), author, proposal, Set.of(inputs));
        engine.submit(TASK, voter, vote(proposal, voter));
        return proposal.decisionId();
    }

    private UUID replace(UUID previous) {
        var proposal = proposal();
        var state = workflow.load(TASK);
        engine.renegotiate(state, author, proposal, previous);
        var fresh = new NegotiationEngine(store, agents);
        assertThrows(SecurityException.class, () -> fresh.submit(TASK, other, vote(proposal, other)));
        fresh.submit(TASK, voter, vote(proposal, voter));
        return proposal.decisionId();
    }

    private void update(String key, String value) {
        states.updateResources(workflow.load(TASK), Map.of(key, value));
    }

    private NegotiationMessage proposal() {
        return new NegotiationMessage(UUID.randomUUID(), UUID.randomUUID(), author.getName(), UUID.randomUUID(),
                PROPOSAL, "Use the contract", List.of(), 1, Instant.now());
    }

    private NegotiationMessage vote(NegotiationMessage proposal, Agent agent) {
        return new NegotiationMessage(UUID.randomUUID(), proposal.negotiationId(), agent.getName(),
                proposal.decisionId(), ACCEPTANCE, "Approved", List.of(), 1, Instant.now());
    }
}
