package negotiation;

import java.time.Duration;

public record NegotiationBudget(
        int maxRounds,
        long maxTokens,
        Duration maxDuration
) {
    public static final NegotiationBudget DEFAULT = new NegotiationBudget(3, 4096, Duration.ofMinutes(5));

    public NegotiationBudget {
        if (maxRounds < 1 || maxTokens < 1 || maxDuration == null || !maxDuration.isPositive()) {
            throw new IllegalArgumentException("Round, token and duration limits must be positive");
        }
    }
}
