package execution;

import domain.AgentEvent;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Serialize ownership transitions with stream writes. No remote calls inside a transition. */
public interface ExecutionReservationStore {
    @FunctionalInterface
    interface Transition {
        ExecutionReservation apply(ExecutionReservation previous, Instant now, FencingToken nextToken);
    }

    Optional<ExecutionReservation> reservation(UUID executionId);

    ExecutionReservation transition(UUID task, UUID execution, Long expectedVersion,
                                    AgentEvent result, Transition change);
}
