package decision;

import java.util.Set;
import java.util.UUID;

@FunctionalInterface
public interface ChangeImpactAnalyzer {
    Set<UUID> findAffectedDecisions(String resourceId);

    default Set<UUID> findAffectedDecisions(ResourceChangedEvent event) {
        return findAffectedDecisions(event.resourceId());
    }
}
