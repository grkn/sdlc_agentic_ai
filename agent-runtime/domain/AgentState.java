package domain;

import java.util.UUID;

public record AgentState(
        UUID taskId,
        long version,
        TaskStatus status,
        String currentAgent,
        int retryCount
) {
    public static AgentState initial(UUID taskId) {
        return new AgentState(taskId, 0, TaskStatus.CREATED, null, 0);
    }

    public static AgentState initial(String taskId) {
        return initial(TaskIds.from(taskId));
    }
}
