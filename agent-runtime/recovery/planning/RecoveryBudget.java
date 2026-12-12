package recovery.planning;

import java.time.Duration;

public record RecoveryBudget(int maxRecoveryAttempts, int maxReplans, int maxCompensationAttempts,
                             long maxTokens, Duration maxDuration) {
    public RecoveryBudget {
        if (maxRecoveryAttempts < 1 || maxReplans < 0 || maxCompensationAttempts < 0 || maxTokens < 0
                || !maxDuration.isPositive()) throw new IllegalArgumentException("Invalid recovery budget");
    }
}
