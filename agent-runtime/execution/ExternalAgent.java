package execution;

import domain.Action;
import domain.Agent;
import domain.AgentContext;
import domain.AgentResult;

/** Adapters must enforce the precondition atomically at the destination. */
public interface ExternalAgent extends Agent {
    /** Opt in only if the destination supports fenced, idempotent cancellation. */
    default boolean supportsSafeCancellation(Action action) {
        return false;
    }

    @Override
    default ExecutionCharacteristics characteristics(Action action) {
        return new ExecutionCharacteristics(ExecutionCharacteristics.Reversibility.UNKNOWN,
                supportsSafeCancellation(action), false, true);
    }

    AgentResult execute(AgentContext context, ExecutionPrecondition precondition);

    @Override
    default AgentResult execute(AgentContext context) {
        throw new IllegalStateException("External actions require a fenced reservation");
    }
}
