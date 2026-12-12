package decision;

import domain.ContextDependency;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Immutable acceptance record. Current validity is derived separately from the active resources. */
public record AgentDecision(UUID decisionId, ContextDependency reference,
                            List<DecisionDependency> dependencies, DecisionProvenance provenance,
                            UUID taskId, UUID acceptanceEventId, Set<String> participants, UUID replaces) {
    public AgentDecision {
        participants = Set.copyOf(participants);
        dependencies = List.copyOf(dependencies);
        if (dependencies.stream().anyMatch(dep -> !dep.decisionId().equals(decisionId))) {
            throw new IllegalArgumentException("Dependency belongs to another decision");
        }
    }

    public Set<String> inputs() {
        return dependencies.stream().map(DecisionDependency::dependencyId).collect(Collectors.toUnmodifiableSet());
    }

    public Set<UUID> parents() {
        return inputs().stream().filter(key -> key.startsWith("decision:"))
                .map(key -> UUID.fromString(key.substring("decision:".length())))
                .collect(Collectors.toUnmodifiableSet());
    }
}
