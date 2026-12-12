package state;

import java.util.UUID;

public final class ConcurrencyConflictException extends IllegalStateException {
    public ConcurrencyConflictException(UUID taskId, long expectedVersion) {
        super("Version conflict for task " + taskId + " at expected version " + expectedVersion);
    }
}
