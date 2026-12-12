package execution;

import java.time.Duration;
import java.util.UUID;

import static execution.CompensationStatus.*;

final class CompensationCoordinator {
    private final ExecutionReservationStore store;
    private final Duration lease;

    CompensationCoordinator(ExecutionReservationStore store, Duration lease) {
        this.store = store;
        this.lease = lease;
    }

    ExecutionReservation request(ExecutionReservation execution) {
        return store.transition(execution.taskId(), execution.executionId(), null, null, (current, now, token) -> {
            if (!current.external() || (current.status() != ExecutionStatus.SUCCEEDED
                    && current.status() != ExecutionStatus.APPLIED_UNCOMMITTED)) {
                throw new IllegalStateException("Compensation requires a confirmed external effect");
            }
            if (current.compensation().status() != NONE) return current;
            return current.withCompensation(current.compensation().withStatus(REQUIRED));
        });
    }

    ExecutionReservation run(ExecutionReservation execution, CompensationHandler handler) {
        var claim = store.transition(execution.taskId(), execution.executionId(), null, null, (current, now, token) -> {
            var undo = current.compensation();
            if (undo.status() != REQUIRED && undo.status() != FAILED
                    && !(undo.status() == RUNNING && !now.isBefore(undo.expiresAt()))) {
                throw new IllegalStateException("Compensation is not available");
            }
            return current.withCompensation(new Compensation(RUNNING, UUID.randomUUID(), token.value(), now.plus(lease)));
        });
        try {
            handler.compensate(claim, new IdempotencyKey(claim.idempotencyKey()).compensation());
        } catch (RuntimeException failure) {
            try {
                finish(claim, FAILED);
            } catch (RuntimeException lost) {
                failure.addSuppressed(lost);
            }
            throw failure;
        }
        return finish(claim, COMPENSATED);
    }

    private ExecutionReservation finish(ExecutionReservation claim, CompensationStatus status) {
        return store.transition(claim.taskId(), claim.executionId(), null, null, (current, now, token) -> {
            if (!claim.compensation().equals(current.compensation()) || !now.isBefore(current.compensation().expiresAt())) {
                throw new IllegalStateException("Lost or expired compensation lease");
            }
            return current.withCompensation(current.compensation().withStatus(status));
        });
    }
}
