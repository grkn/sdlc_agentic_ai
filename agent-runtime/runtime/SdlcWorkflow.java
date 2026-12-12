package runtime;

import agents.AgentRegistry;
import classifier.EvidenceFailureClassifier;
import classifier.FailureClassification;
import classifier.FailureContext;
import classifier.FailureType;
import context.ContextManager;
import domain.Action;
import domain.AgentRuntimeState;
import domain.EventType;
import execution.SdlcScheduler;
import java.util.List;
import java.util.Map;
import negotiation.NegotiationEngine;
import planner.SdlcPlanner;
import policy.SdlcPolicyEngine;
import state.EventStore;
import state.StateManager;

/** Synchronous, restartable workflow for the two-line-item acceptance scenario. */
public final class SdlcWorkflow {
    private final StateManager states;
    private final AgentRegistry agents;
    private final SdlcScheduler scheduler;
    private final AgentRuntime runtime;
    private final NegotiationEngine negotiations;

    public SdlcWorkflow(EventStore store) {
        this(store, AgentRegistry.standard(), 2);
    }

    public SdlcWorkflow(EventStore store, AgentRegistry agents, int maxReworks) {
        this.agents = agents;
        negotiations = new NegotiationEngine(store, agents);
        states = new StateManager(store);
        scheduler = new SdlcScheduler(states, agents);
        runtime = new AgentRuntime(new EvidenceFailureClassifier(), new SdlcPlanner(agents),
                new SdlcPolicyEngine(maxReworks), scheduler, states);
    }

    public NegotiationEngine negotiations() {
        return negotiations;
    }

    public void create(String taskId, int first, int second, boolean omitSecondOnFirstAttempt) {
        Math.addExact(first, second); // Reject unrepresentable totals before recording a task.
        states.createTask(taskId, "Sum " + first + " and " + second, Map.of(
                "first", first, "second", second, "omitSecondOnFirstAttempt", omitSecondOnFirstAttempt));
    }

    public AgentRuntimeState load(String taskId) {
        var state = states.load(taskId);
        if (state.lastEvent() == null) {
            throw new IllegalArgumentException("Unknown task " + taskId);
        }
        return state;
    }

    public boolean requiresCognitiveRetry(String taskId, Action action) {
        var state = load(taskId);
        return !ContextManager.canReuse(state.snapshots().get(action), state, agents.forAction(action), action);
    }

    public AgentRuntimeState run(String taskId) {
        var state = load(taskId);
        while (true) {
            var next = advance(state);
            if (next.agentState().version() == state.agentState().version()) {
                return next;
            }
            state = next;
        }
    }

    public AgentRuntimeState step(String taskId) {
        return advance(load(taskId));
    }

    private AgentRuntimeState advance(AgentRuntimeState state) {
        var event = state.lastEvent();
        var data = event.payload();
        switch (event.type()) {
            case TASK_CREATED, REQUIREMENT_DEFINED, DESIGN_COMPLETED, CODE_GENERATED -> runtime.plan(state, null);
            case PRODUCT_OWNER_STARTED, ARCHITECT_STARTED, DEVELOPER_STARTED, TEST_STARTED ->
                    scheduler.executePending(state);
            case TEST_FAILED, AGENT_FAILED -> runtime.handleFailure(state, failureContext(state));
            case RETRY_REQUESTED -> scheduler.startRetry(state);
            case FAILURE_CLASSIFIED -> runtime.plan(state, new FailureClassification(
                    FailureType.valueOf(data.required("type").asText()), data.required("evidence").asText(),
                    data.required("recommendedAgent").asText(), data.required("confidence").doubleValue()));
            case TEST_PASSED, APPROVAL_REQUESTED, PROPOSAL_REJECTED -> { return state; }
        }
        return states.load(state.taskId());
    }

    private FailureContext failureContext(AgentRuntimeState state) {
        var values = state.sharedContext();
        var expected = values.get("expected");
        var actual = values.get("actual");
        if ("INFRASTRUCTURE_ERROR".equals(values.get("failureKind"))) {
            return new FailureContext(expected, actual, List.of("Infrastructure unavailable"));
        }
        if (state.lastEvent().type() != EventType.TEST_FAILED) {
            return new FailureContext(expected, actual, List.of("Non-test failure"));
        }
        return new FailureContext(expected, actual, List.of(
                "Requirement specifies " + expected,
                "Architecture supports " + values.get("reference"),
                "Implementation returns " + values.get("developerResult")));
    }
}
