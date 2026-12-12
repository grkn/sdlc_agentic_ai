package execution;

import java.util.UUID;

public record GuardContext(UUID projectId, UUID workflowId, long projectFence, long workflowFence, long taskFence) {}
