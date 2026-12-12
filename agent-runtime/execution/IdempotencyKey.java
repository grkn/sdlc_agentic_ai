package execution;

import java.util.UUID;

public record IdempotencyKey(String value) {
    public static IdempotencyKey forExecution(UUID task, UUID execution) {
        return new IdempotencyKey(task + "/" + execution);
    }

    public IdempotencyKey compensation() {
        return new IdempotencyKey(value + "/compensate");
    }
}
