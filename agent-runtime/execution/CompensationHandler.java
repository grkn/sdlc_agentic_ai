package execution;

/** Return only after confirming the undo. Use reservation.compensation() for the undo fence and deduplicate the key. */
@FunctionalInterface
public interface CompensationHandler {
    void compensate(ExecutionReservation reservation, IdempotencyKey compensationKey);
}
