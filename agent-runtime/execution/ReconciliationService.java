package execution;

import domain.AgentResult;

/** NOT_APPLIED requires definitive evidence that the original request cannot still take effect. */
@FunctionalInterface
public interface ReconciliationService {
    enum Outcome { APPLIED, NOT_APPLIED, UNKNOWN }

    record Observation(Outcome outcome, AgentResult result) {
        public Observation {
            java.util.Objects.requireNonNull(outcome);
            if ((outcome == Outcome.APPLIED) != (result != null)) {
                throw new IllegalArgumentException("Only confirmed effects require a result");
            }
        }
    }

    Observation inspect(ExecutionReservation reservation);
}
