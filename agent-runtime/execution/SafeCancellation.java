package execution;

/** Cancel only the supplied fenced attempt. Repeated requests must be idempotent. */
@FunctionalInterface
public interface SafeCancellation {
    ReconciliationService.Observation cancel(ExecutionReservation receipt);
}
