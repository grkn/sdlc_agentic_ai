package runtime;

import agents.AgentRegistry;
import artifact.ArtifactManager;
import artifact.ArtifactStore;
import classifier.EvidenceFailureClassifier;
import classifier.FailureClassification;
import classifier.FailureContext;
import classifier.FailureType;
import context.ContextManager;
import domain.Action;
import domain.AgentRuntimeState;
import domain.EventType;
import execution.SdlcScheduler;
import execution.ExecutionCoordinator;
import execution.ExecutionReservation;
import java.util.List;
import java.util.UUID;
import recovery.RecoveryCoordinator;
import recovery.RecoveryCoordinator.Result;
import recovery.planning.RecoveryPlan;
import java.util.Map;
import decision.ExecutionGuard;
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
    private final EvidenceFailureClassifier classifier = new EvidenceFailureClassifier();
    private final SdlcPolicyEngine policy;
    private final SdlcPlanner planner;
    private final NegotiationEngine negotiations;
    private recovery.planning.RecoveryBudget recoveryBudget;
    private java.util.function.Function<AgentRuntimeState, recovery.RecoveryCoordinator.Advice> advice;

    /** Enable change detection before each scheduler step on attached tasks. */
    public void enableRecovery(recovery.planning.RecoveryBudget budget,
                               java.util.function.Function<AgentRuntimeState, recovery.RecoveryCoordinator.Advice> source) {
        recoveryBudget = java.util.Objects.requireNonNull(budget);
        advice = java.util.Objects.requireNonNull(source);
    }

    public SdlcWorkflow(EventStore store) {
        this(store, AgentRegistry.standard(), 2);
    }

    public SdlcWorkflow(EventStore store, AgentRegistry agents, int maxReworks) {
        this(store, agents, maxReworks, java.time.Duration.ofMinutes(5));
    }

    public SdlcWorkflow(EventStore store, AgentRegistry agents, int maxReworks, java.time.Duration lease) {
        this.agents = agents;
        negotiations = new NegotiationEngine(store, agents);
        states = new StateManager(store);
        scheduler = new SdlcScheduler(states, agents, lease);
        planner = new SdlcPlanner(agents);
        policy = new SdlcPolicyEngine(maxReworks);
        runtime = new AgentRuntime(classifier, planner, policy, scheduler, states);
    }

    public reasoning.orchestration.ReasoningEngine reasoning(UUID project,
            reasoning.integration.ReasoningServices services) {
        var contexts = new reasoning.integration.ContextManagerPort(states, project);
        var gate = new reasoning.integration.PolicyEnginePort(contexts, policy, planner, agents,
                negotiations, services.authority(), services.policyVersion());
        return new reasoning.orchestration.ReasoningEngine(recovery(project), services, gate, classifier);
    }

    public ArtifactManager artifacts(ArtifactStore storage) {
        return new ArtifactManager(states, storage);
    }

    public ExecutionReservation cancelPending(String taskId) {
        return scheduler.cancelPending(taskId);
    }

    public recovery.RecoveryCoordinator recovery(java.util.UUID project) {
        return new recovery.RecoveryCoordinator(states.eventStore(), project, executions(), negotiations);
    }

    public ExecutionCoordinator executions() {
        return scheduler.executions();
    }

    public ExecutionGuard executionGuard() {
        return states.executionGuard();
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

    /** Run one attached task up to a new failure or a terminal boundary under a committed plan claim. */
    public RecoveryPlan dispatchTask(UUID project, UUID planId, UUID key) {
        var control = recovery(project);
        var journal = control.read();
        var plan = journal.require(planId, RecoveryPlan.class);
        var action = plan.actions().get(key);
        if (action == null || action.kind() != RecoveryPlan.Kind.REPLAN ||
                !((recovery.RecoveryStore) states.eventStore()).projectOf(action.subject()).filter(project::equals).isPresent())
            throw new IllegalArgumentException("Expected a task planning action in this project");
        if (!new recovery.Hierarchy(journal).holds(action.subject()).isEmpty())
            throw new IllegalStateException("Suspended task");
        return control.dispatch(plan, key, a -> runTaskAttempt(a.subject()));
    }

    private Result runTaskAttempt(UUID task) {
        var state = states.load(task);
        while (true) {
            var next = advance(state);
            var event = next.lastEvent();
            var references = List.of(event.eventId().toString());
            if (event.type() == EventType.TEST_PASSED)
                return new Result(null, "Test passed", references);
            if (event.type() == EventType.TEST_FAILED || event.type() == EventType.AGENT_FAILED)
                return Result.failed(failureContext(next), references);
            if (next.agentState().version() == state.agentState().version())
                return new Result(FailureType.UNKNOWN, "Task stopped at " + event.type(), references);
            state = next;
        }
    }

    private AgentRuntimeState advance(AgentRuntimeState state) {
        if (recoveryBudget != null && states.eventStore() instanceof recovery.RecoveryStore ledger) {
            var project = ledger.projectOf(state.taskId());
            if (project.isPresent()) {
                var coordinator = recovery(project.get());
                coordinator.scan(state.taskId(), advice.apply(state), recoveryBudget);
                if (!new recovery.Hierarchy(coordinator.read()).holds(state.taskId()).isEmpty()) return state;
            }
        }
        var event = state.lastEvent();
        switch (event.type()) {
            case TASK_CREATED, REQUIREMENT_DEFINED, DESIGN_COMPLETED, CODE_GENERATED -> runtime.plan(state, null);
            case PRODUCT_OWNER_STARTED, ARCHITECT_STARTED, DEVELOPER_STARTED, TEST_STARTED ->
                    scheduler.executePending(state);
            case TEST_FAILED, AGENT_FAILED -> runtime.handleFailure(state, failureContext(state));
            case RETRY_REQUESTED -> scheduler.startRetry(state);
            case FAILURE_CLASSIFIED -> runtime.plan(state, FailureClassification.fromEvent(event));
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
