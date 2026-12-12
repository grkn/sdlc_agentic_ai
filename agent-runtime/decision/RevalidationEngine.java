package decision;

import domain.AgentEvent;
import domain.ContextDependency;
import domain.ContextSnapshot;
import java.util.List;
import java.util.UUID;
import state.StateManager;

/** Derive the graph and current resources from the same read used by the append check. */
public record RevalidationEngine(DecisionDependencyGraph graph, InvalidationEngine.Result result) {
    public static RevalidationEngine replay(UUID taskId, List<AgentEvent> events) {
        var graph = DecisionDependencyGraph.replay(events);
        var state = StateManager.replay(taskId, events);
        return new RevalidationEngine(graph, new InvalidationEngine().evaluate(graph, state.resources()));
    }

    public List<String> changed(ContextSnapshot snapshot, UUID taskId, long version) {
        if (!snapshot.taskId().equals(taskId) || snapshot.stateVersion() > version) {
            throw new IllegalArgumentException("Invalid decision snapshot");
        }
        return snapshot.dependencies().stream()
                .filter(dep -> !dep.equals(result.usable().get(dep.resourceId())))
                .map(ContextDependency::resourceId).toList();
    }

    public void requireValid(UUID decisionId) {
        if (result.validity().get(decisionId) != DecisionStatus.VALID) {
            throw new IllegalStateException("Decision is unavailable or no longer valid: " + decisionId);
        }
    }
}
