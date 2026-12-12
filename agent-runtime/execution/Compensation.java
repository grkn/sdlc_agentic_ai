package execution;

import java.time.Instant;
import java.util.UUID;

/** An undo attempt has its own lease and fence. The original execution receipt stays intact. */
public record Compensation(CompensationStatus status, UUID attemptId, long fencingToken, Instant expiresAt) {
    public static final Compensation NONE = new Compensation(CompensationStatus.NONE, null, 0, null);

    Compensation withStatus(CompensationStatus next) {
        return new Compensation(next, attemptId, fencingToken, expiresAt);
    }
}
