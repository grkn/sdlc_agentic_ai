package execution;

import static execution.CancellationStatus.*;
import static execution.ExecutionStatus.*;

/** Confirmation means publication is fenced locally or the destination confirmed no effect. */
final class ExecutionCancellation {
    private ExecutionCancellation() {}

    static ExecutionReservation request(ExecutionReservation current, java.time.Instant now) {
        if (current.external() && current.status() == RUNNING && !now.isBefore(current.expiresAt())) {
            current = current.withStatus(RECONCILIATION_REQUIRED);
        }
        if (current.cancellationStatus() != NONE) return current;
        return switch (current.status()) {
            case RESERVED, RELEASED, EXPIRED, ABORTED -> current.withStatus(ABORTED).withCancellation(CONFIRMED);
            case RUNNING -> current.external() ? current.withCancellation(REQUESTED)
                    : current.withStatus(ABORTED).withCancellation(CONFIRMED);
            case UNKNOWN, RECONCILIATION_REQUIRED -> current.withCancellation(REQUESTED);
            case APPLIED_UNCOMMITTED, SUCCEEDED, FAILED -> current.withCancellation(TOO_LATE);
        };
    }
}
