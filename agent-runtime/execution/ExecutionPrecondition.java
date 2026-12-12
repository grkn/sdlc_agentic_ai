package execution;

import decision.DecisionDependency;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ExecutionPrecondition(UUID decisionId, long expectedDecisionVersion,
                                    List<DecisionDependency> dependencies, long fencingToken,
                                    String idempotencyKey, Instant expiresAt, GuardContext guard, java.util.Map<UUID, Long> decisionVersions) {
    public ExecutionPrecondition {
        decisionVersions = java.util.Map.copyOf(decisionVersions);
        dependencies = List.copyOf(dependencies);
    }
}
