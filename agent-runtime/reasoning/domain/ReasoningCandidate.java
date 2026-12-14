package reasoning.domain;

import java.time.Instant;
import java.util.*;

public record ReasoningCandidate(UUID id, UUID sessionId, List<UUID> parents, Draft draft, String fingerprint,
                                 UUID snapshotId, String strategy, int depth, Operation operation, Instant createdAt) {
    public enum Operation { GENERATE, EXPAND, REPAIR, MERGE, REVALIDATE }
    public record Draft(String artifactReference, String contentHash, Map<String,String> assumptions, String rationale) {
        public Draft {
            assumptions = Map.copyOf(assumptions);
            if (artifactReference.isBlank() || contentHash.isBlank() || rationale.isBlank())
                throw new IllegalArgumentException("Incomplete candidate");
        }
    }
    public ReasoningCandidate { parents = List.copyOf(parents); }
}
