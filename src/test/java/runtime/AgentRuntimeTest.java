package runtime;

import classifier.FailureClassification;
import classifier.FailureContext;
import domain.Agent;
import domain.AgentContext;
import domain.AgentEvent;
import domain.EventType;
import domain.TaskIds;
import domain.AgentResult;
import domain.AgentState;
import domain.TaskStatus;
import domain.TransitionProposal;
import execution.AgentExecutor;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import planner.PlanningResult;
import policy.PolicyDecision;
import state.InMemoryEventStore;
import state.StateManager;

import static classifier.FailureType.IMPLEMENTATION_ERROR;
import static classifier.FailureType.UNKNOWN;
import static org.junit.jupiter.api.Assertions.*;

class AgentRuntimeTest {
    private final InMemoryEventStore store = new InMemoryEventStore();
    private final StateManager states = new StateManager(store);
    private final List<TransitionProposal> scheduled = new ArrayList<>();
    private final List<AgentContext> executions = new ArrayList<>();
    private final Agent developer = new Agent() {
        @Override
        public String getName() {
            return "Developer";
        }

        @Override
        public AgentResult execute(AgentContext context) {
            executions.add(context);
            return new AgentResult(TaskStatus.FAILED, "Expected 100, got 90");
        }
    };
    private final FailureContext failure = new FailureContext(100, 90, List.of(
            "Requirement specifies 100", "Architecture supports 100", "Implementation returns 90"));

    private TransitionProposal proposal(String action) {
        return new TransitionProposal(developer, action, TaskStatus.COMPLETED);
    }

    private AgentEvent started(String taskId, long sequence) {
        return new AgentEvent(UUID.randomUUID(), TaskIds.from(taskId), sequence, EventType.TEST_STARTED, 1,
                Instant.now(), JsonNodeFactory.instance.objectNode().put("goal", "Fix calculation"));
    }

    @Test
    void classifiesAndPlansUsingReplayedStateBeforeScheduling() {
        store.append(started("task", 1));
        var failed = AgentExecutor.direct().execute(states.load("task").agentState(), proposal("TEST"));
        store.append(failed);
        var classification = new FailureClassification(IMPLEMENTATION_ERROR,
                String.join("\n", failure.evidence()), "Developer", 0.95);
        var fix = proposal("Correct calculation");
        var expected = new AgentState(TaskIds.from("task"), 3, TaskStatus.FAILED, "Tester", 0);
        var runtime = new AgentRuntime(
                context -> {
                    assertSame(failure, context);
                    return classification;
                },
                (state, result) -> {
                    assertEquals(expected, state.agentState());
                    assertEquals("Fix calculation", state.goal());
                    assertEquals(EventType.FAILURE_CLASSIFIED, state.lastEvent().type());
                    assertSame(classification, result);
                    return new PlanningResult("plan-1", List.of(fix), "Correct the implementation.");
                },
                (state, proposal) -> {
                    assertEquals(expected, state.agentState());
                    assertSame(fix, proposal);
                    return new PolicyDecision(true, false, "Allowed");
                },
                scheduled::add, states);

        runtime.handleFailure("task", failure);
        assertEquals(List.of(fix), scheduled);
        assertEquals(1, executions.size());
        assertEquals(expected, states.load("task").agentState());
    }

    @Test
    void evaluatesEveryProposalAndOnlySchedulesAllowedActionsInOrder() {
        var first = proposal("Inspect");
        var last = proposal("Test");
        var proposals = List.of(proposal("Reject"), first, proposal("Review"), last);
        var evaluated = new ArrayList<TransitionProposal>();
        var runtime = new AgentRuntime(
                context -> new FailureClassification(IMPLEMENTATION_ERROR, "Mismatch", "Developer", 0.95),
                (state, classification) -> new PlanningResult("plan-2", proposals, "Investigate mismatch."),
                (state, proposal) -> {
                    assertEquals(new AgentState(TaskIds.from("task"), 1, TaskStatus.CREATED, null, 0), state.agentState());
                    evaluated.add(proposal);
                    return switch (proposal.action()) {
                        case "Reject" -> new PolicyDecision(false, false, "Forbidden");
                        case "Review" -> new PolicyDecision(true, true, "Approval required");
                        default -> new PolicyDecision(true, false, "Allowed");
                    };
                },
                scheduled::add, states);

        runtime.handleFailure("task", failure);
        assertEquals(proposals, evaluated);
        assertEquals(List.of(first, last), scheduled);
        assertTrue(executions.isEmpty());
        var events = store.getEvents("task");
        assertEquals(3, events.size());
        assertEquals(EventType.FAILURE_CLASSIFIED, events.getFirst().type());
        var rejected = events.get(1);
        var approval = events.getLast();
        assertEquals(EventType.PROPOSAL_REJECTED, rejected.type());
        assertEquals(2, rejected.sequence());
        assertEquals("Forbidden", rejected.payload().path("reason").asText());
        assertEquals("Reject", rejected.payload().path("action").asText());
        assertEquals(EventType.APPROVAL_REQUESTED, approval.type());
        assertEquals(3, approval.sequence());
        assertEquals("Review", approval.payload().path("action").asText());
        assertEquals("Developer", approval.payload().path("agentName").asText());
        assertNotEquals(rejected.eventId(), approval.eventId());
        assertEquals(new AgentState(TaskIds.from("task"), 3, TaskStatus.CREATED, null, 0), states.load("task").agentState());
    }

    @Test
    void rejectionTakesPrecedenceOverApproval() {
        var runtime = new AgentRuntime(
                context -> new FailureClassification(UNKNOWN, "Unclear", null, 0),
                (state, classification) -> new PlanningResult("plan-3", List.of(proposal("Edit")), "Review."),
                (state, proposal) -> new PolicyDecision(false, true, "Forbidden"),
                scheduled::add, states);
        runtime.handleFailure("task", failure);
        assertTrue(scheduled.isEmpty());
        assertEquals(List.of(EventType.FAILURE_CLASSIFIED, EventType.PROPOSAL_REJECTED), store.getEvents("task").stream()
                .map(AgentEvent::type).toList());
    }

    @Test
    void emptyPlanSkipsEvaluationAndScheduling() {
        var unknown = new FailureClassification(UNKNOWN, "Insufficient evidence", null, 0);
        var runtime = new AgentRuntime(context -> unknown, (state, classification) -> {
            assertSame(unknown, classification);
            return new PlanningResult("plan-4", List.of(), "Insufficient evidence.");
        }, (state, proposal) -> fail("No proposal to evaluate"), scheduled::add, states);
        runtime.handleFailure("task", failure);
        assertTrue(scheduled.isEmpty());
        assertEquals(1, store.getEvents("task").size());
        assertEquals("UNKNOWN", states.load("task").lastEvent().payload().path("type").asText());
    }

    @Test
    void directExecutorRecordsTheActualResultAndExecutionId() {
        AgentState state = states.record(AgentState.initial("task"), started("task", 1));
        var event = AgentExecutor.direct().execute(state, proposal("TEST"));
        var context = executions.getFirst();
        assertEquals(TaskIds.from("task").toString(), context.taskId());
        assertEquals(1, context.stateVersion());
        assertEquals("TEST", context.sharedContext().get("action"));
        assertEquals(TaskStatus.COMPLETED, context.sharedContext().get("targetStatus"));
        assertNotNull(event.eventId());
        assertNotNull(event.occurredAt());
        assertEquals(2, event.sequence());
        assertEquals(EventType.TEST_FAILED, event.type());
        assertEquals(context.executionId(), event.payload().path("executionId").asText());
        assertEquals("FAILED", event.payload().path("status").asText());
        assertEquals("Expected 100, got 90", event.payload().path("detail").asText());
        states.record(state, event);
        assertEquals(new AgentState(TaskIds.from("task"), 2, TaskStatus.FAILED, "Tester", 0), states.load("task").agentState());
    }

    @Test
    void rejectsUnrelatedOrOutOfOrderEventsBeforeAppend() {
        AgentState state = AgentState.initial("task");
        assertThrows(IllegalArgumentException.class, () -> states.record(state, started("other", 1)));
        var gap = assertThrows(IllegalStateException.class, () -> states.record(state, started("task", 2)));
        assertEquals("Invalid event sequence", gap.getMessage());
        assertTrue(store.getEvents("task").isEmpty());
        assertTrue(store.getEvents("other").isEmpty());
    }

    @Test
    void duplicateSequenceIsRejectedBeforeAppending() {
        var first = started("task", 1);
        var state = states.record(AgentState.initial("task"), first);
        var duplicate = assertThrows(IllegalStateException.class, () -> states.record(state, first));
        assertEquals("Invalid event sequence", duplicate.getMessage());
        assertEquals(List.of(first), store.getEvents("task"));
    }

    @Test
    void storeChecksSequenceIndependentlyForEachTask() {
        var first = started("task", 1);
        store.append(first);
        store.append(started("other", 1));
        assertThrows(IllegalStateException.class, () -> store.append(started("task", 1)));
        assertThrows(IllegalStateException.class, () -> store.append(started("task", 3)));
        assertEquals(List.of(first), store.getEvents("task"));
        assertEquals(1, store.getEvents("other").size());
    }
}
