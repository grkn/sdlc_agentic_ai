package negotiation;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record NegotiationSession(
        UUID taskId,
        UUID negotiationId,
        UUID decisionId,
        NegotiationBudget budget,
        Instant startedAt,
        long tokensUsed,
        List<NegotiationMessage> messages,
        Status status,
        ConflictResolver.Cause cause
) {
    public enum Status { OPEN, ACCEPTED, REJECTED, ESCALATED }

    public NegotiationSession {
        messages = List.copyOf(messages);
    }

    public int round() {
        return messages.getLast().round();
    }

    public boolean expiredAt(Instant now) {
        return status == Status.OPEN && Duration.between(startedAt, now).compareTo(budget.maxDuration()) >= 0;
    }
}
