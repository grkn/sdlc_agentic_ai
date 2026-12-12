package execution;

import domain.Action;
import decision.DecisionDependency;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ExecutionReservation(UUID reservationId, UUID taskId, UUID executionId,
                                   UUID decisionId, long decisionVersion, long fencingToken,
                                   String idempotencyKey, String ownerAgentId, ExecutionStatus status,
                                   Instant reservedAt, Instant expiresAt, Action action, long stateVersion,
                                   boolean external, boolean safelyCancellable, List<DecisionDependency> dependencies,
                                   CancellationStatus cancellationStatus, Compensation compensation,
                                   GuardContext guard, java.util.Map<UUID, Long> decisionVersions,
                                   ExecutionCharacteristics characteristics) {
    public ExecutionReservation {
        if (decisionVersions == null) decisionVersions = decisionId == null ? java.util.Map.of()
                : java.util.Map.of(decisionId, decisionVersion);
        decisionVersions = java.util.Map.copyOf(decisionVersions);
        if (characteristics == null) characteristics = new ExecutionCharacteristics(
                ExecutionCharacteristics.Reversibility.UNKNOWN, safelyCancellable, false, external);
        dependencies = List.copyOf(dependencies);
        if (cancellationStatus == null) cancellationStatus = CancellationStatus.NONE;
        if (compensation == null) compensation = Compensation.NONE;
    }

    public ExecutionPrecondition precondition() {
        return new ExecutionPrecondition(decisionId, decisionVersion, dependencies, fencingToken, idempotencyKey, expiresAt, guard, decisionVersions);
    }

    public ExecutionReservation withGuard(GuardContext context) {
        return new ExecutionReservation(reservationId, taskId, executionId, decisionId, decisionVersion,
                fencingToken, idempotencyKey, ownerAgentId, status, reservedAt, expiresAt, action,
                stateVersion, external, safelyCancellable, dependencies, cancellationStatus, compensation,
                context, decisionVersions, characteristics);
    }

    ExecutionReservation withStatus(ExecutionStatus next) {
        return copy(next, cancellationStatus, compensation);
    }

    ExecutionReservation withCancellation(CancellationStatus next) {
        return copy(status, next, compensation);
    }

    ExecutionReservation withCompensation(Compensation next) {
        return copy(status, cancellationStatus, next);
    }

    private ExecutionReservation copy(ExecutionStatus next, CancellationStatus cancellation, Compensation undo) {
        return new ExecutionReservation(reservationId, taskId, executionId, decisionId, decisionVersion,
                fencingToken, idempotencyKey, ownerAgentId, next, reservedAt, expiresAt, action,
                stateVersion, external, safelyCancellable, dependencies, cancellation, undo, guard, decisionVersions, characteristics);
    }
}
