package domain;

import java.util.Map;
import java.util.UUID;

public record AgentRuntimeState(String goal, AgentState agentState,
                                Map<String, Object> sharedContext, AgentEvent lastEvent,
                                Map<String, ContextDependency> resources,
                                Map<Action, ContextSnapshot> snapshots) {
    public AgentRuntimeState {
        sharedContext = Map.copyOf(sharedContext);
        resources = Map.copyOf(resources);
        snapshots = Map.copyOf(snapshots);
    }

    public AgentRuntimeState(String goal, AgentState agentState) {
        this(goal, agentState, Map.of(), null);
    }

    public AgentRuntimeState(String goal, AgentState agentState, Map<String, Object> sharedContext, AgentEvent lastEvent) {
        this(goal, agentState, sharedContext, lastEvent, Map.of(), Map.of());
    }

    public UUID taskId() {
        return agentState.taskId();
    }
}
