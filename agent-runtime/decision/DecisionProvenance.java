package decision;

import domain.ContextSnapshot;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record DecisionProvenance(
        UUID decisionId,
        UUID negotiationId,
        UUID contextSnapshotId,
        List<UUID> parentDecisionIds,
        List<String> evidenceReferences,
        String modelId,
        String promptVersion,
        String policyVersion,
        Instant createdAt
) {
    public DecisionProvenance {
        parentDecisionIds = List.copyOf(parentDecisionIds);
        evidenceReferences = List.copyOf(evidenceReferences);
    }

    public record Generation(String modelId, String promptVersion, String policyVersion) {}

    public static DecisionProvenance accepted(UUID decisionId, UUID negotiationId, ContextSnapshot snapshot,
                                              List<String> evidence, Generation generation, Instant at) {
        var parents = snapshot == null ? List.<UUID>of() : snapshot.dependencies().stream()
                .map(domain.ContextDependency::resourceId).filter(key -> key.startsWith("decision:"))
                .map(key -> UUID.fromString(key.substring("decision:".length()))).toList();
        return new DecisionProvenance(decisionId, negotiationId, snapshot == null ? null : snapshot.contextId(),
                parents, evidence.stream().distinct().toList(), generation == null ? null : generation.modelId(),
                generation == null ? null : generation.promptVersion(), generation == null ? null : generation.policyVersion(), at);
    }
}
