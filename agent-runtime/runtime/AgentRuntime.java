package runtime;

import classifier.FailureClassification;
import classifier.FailureClassifier;
import classifier.FailureContext;
import domain.AgentRuntimeState;
import domain.EventType;
import domain.TaskStatus;
import execution.AgentScheduler;
import java.util.Map;
import planner.Planner;
import policy.PolicyEngine;
import state.StateManager;

public class AgentRuntime {
    private final FailureClassifier classifier;
    private final Planner planner;
    private final PolicyEngine policyEngine;
    private final AgentScheduler scheduler;
    private final StateManager stateManager;

    public AgentRuntime(
            FailureClassifier classifier,
            Planner planner,
            PolicyEngine policyEngine,
            AgentScheduler scheduler,
            StateManager stateManager) {
        this.classifier = classifier;
        this.planner = planner;
        this.policyEngine = policyEngine;
        this.scheduler = scheduler;
        this.stateManager = stateManager;
    }

    public void handleFailure(String taskId, FailureContext failure) {
        handleFailure(stateManager.load(taskId), failure);
    }

    void handleFailure(AgentRuntimeState state, FailureContext failure) {
        if (state.agentState().status() == TaskStatus.COMPLETED) {
            throw new IllegalStateException("Cannot replan a completed task");
        }
        var classification = classifier.classify(failure);
        stateManager.append(state, EventType.FAILURE_CLASSIFIED, Map.of(
                "type", classification.type().name(), "evidence", classification.evidence(),
                "recommendedAgent", classification.recommendedAgent() == null ? "" : classification.recommendedAgent(),
                "confidence", classification.confidence(),
                "expected", String.valueOf(failure.expected()), "actual", String.valueOf(failure.actual())));
        plan(stateManager.load(state.taskId()), classification);
    }

    void plan(AgentRuntimeState state, FailureClassification classification) {
        var taskId = state.taskId();
        var planningResult = planner.createPlan(state, classification);

        for (var proposal : planningResult.proposals()) {
            var decision = policyEngine.evaluate(state, proposal);

            if (!decision.allowed()) {
                stateManager.recordRejection(taskId, proposal, decision);
                continue;
            }

            if (decision.requiresHumanApproval()) {
                stateManager.requestApproval(taskId, proposal);
                continue;
            }

            scheduler.schedule(proposal);
        }
    }
}
