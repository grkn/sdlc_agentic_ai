package sideeffect;

import execution.ExecutionCharacteristics.Reversibility;
import java.util.*;

public record SideEffect(UUID executionId, UUID stepId, Type type, String resourceId, Reversibility reversibility,
                         String idempotencyKey, Status status, Set<UUID> prerequisites, List<Evidence> evidence,
                         Undo compensation) {
    public enum Type { NONE, INTERNAL_STATE_CHANGE, ARTIFACT_CREATION, ARTIFACT_MODIFICATION, FILE_SYSTEM_CHANGE,
                       DATABASE_CHANGE, EXTERNAL_API_CALL, SOURCE_CONTROL_CHANGE, DEPLOYMENT, NOTIFICATION }
    public enum Status { INTENDED, IN_PROGRESS, APPLIED, NOT_APPLIED, FAILED, UNKNOWN }
    public enum Source { AGENT_DECLARED, RUNTIME_OBSERVED, GRAPH_DERIVED, EXTERNAL_VERIFICATION, HUMAN }
    public enum Undo { NONE, REQUIRED, RUNNING, SUCCEEDED, FAILED }
    public record Evidence(Source source, String reference, String actor) {
        public Evidence {
            if (reference.isBlank() || actor.isBlank()) throw new IllegalArgumentException("Missing evidence");
            Objects.requireNonNull(source);
        }
    }
    public SideEffect {
        prerequisites = Set.copyOf(prerequisites);
        evidence = List.copyOf(evidence);
        if (resourceId.isBlank() || idempotencyKey.isBlank()) throw new IllegalArgumentException("Missing effect identity");
    }
}
