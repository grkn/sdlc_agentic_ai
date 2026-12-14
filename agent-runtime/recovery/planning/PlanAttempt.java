package recovery.planning;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record PlanAttempt(
        UUID attemptId,
        UUID planId,
        long planVersion,
        String strategyFingerprint,
        String contextFingerprint,
        String failureSignature,
        List<String> evidenceReferences,
        AttemptOutcome outcome,
        Instant createdAt
) {
    public PlanAttempt {
        Objects.requireNonNull(attemptId);
        Objects.requireNonNull(planId);
        Objects.requireNonNull(createdAt);
        Objects.requireNonNull(outcome);
        if (planVersion < 1 || strategyFingerprint.isBlank() || contextFingerprint.isBlank())
            throw new IllegalArgumentException("Invalid plan attempt");
        evidenceReferences = List.copyOf(evidenceReferences);
    }
}
