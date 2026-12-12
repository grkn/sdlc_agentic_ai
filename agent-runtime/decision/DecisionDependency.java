package decision;

import domain.ContextDependency;
import java.util.Objects;
import java.util.UUID;

public record DecisionDependency(
        UUID decisionId,
        String dependencyId,
        DependencyType dependencyType,
        long expectedVersion,
        String contentHash
) {
    public DecisionDependency {
        Objects.requireNonNull(decisionId);
        Objects.requireNonNull(dependencyType);
        if (dependencyId == null || dependencyId.isBlank() || dependencyId.length() > 255
                || expectedVersion < 0 || (contentHash != null && contentHash.length() > 128)) {
            throw new IllegalArgumentException("Invalid decision dependency");
        }
    }

    public boolean matches(ContextDependency current) {
        return current != null && dependencyId.equals(current.resourceId()) && expectedVersion == current.version()
                && (contentHash == null || contentHash.equals(current.contentHash()));
    }
}
