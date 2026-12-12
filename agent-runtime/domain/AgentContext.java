package domain;

import java.util.Map;

public record AgentContext(
        String taskId,
        String executionId,
        long stateVersion,
        Map<String, Object> sharedContext
) {}
