package domain;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record ContextSnapshot(
        UUID contextId,
        UUID taskId,
        long stateVersion,
        String agentId,
        List<ContextDependency> dependencies,
        Instant createdAt
) {
    public ContextSnapshot {
        Objects.requireNonNull(contextId, "contextId");
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(createdAt, "createdAt");
        if (stateVersion < 0 || agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("Invalid snapshot version or agent");
        }
        dependencies = List.copyOf(dependencies);
        var ids = new HashSet<String>();
        for (var dependency : dependencies) {
            if (!ids.add(dependency.resourceId())) {
                throw new IllegalArgumentException("Duplicate dependency " + dependency.resourceId());
            }
        }
    }
}
