package negotiation;

import decision.DecisionStatus;
import decision.InvalidationEngine;
import domain.ContextSnapshot;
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
        ConflictResolver.Cause cause,
        ContextSnapshot decisionSnapshot,
        List<String> changedResources,
        boolean superseded
) {
    public enum Status { OPEN, ACCEPTED, REJECTED, ESCALATED }

    public NegotiationSession {
        messages = List.copyOf(messages);
        changedResources = List.copyOf(changedResources);
    }

    public NegotiationSession(UUID taskId, UUID negotiationId, UUID decisionId, NegotiationBudget budget,
                              Instant startedAt, long tokensUsed, List<NegotiationMessage> messages,
                              Status status, ConflictResolver.Cause cause) {
        this(taskId, negotiationId, decisionId, budget, startedAt, tokensUsed, messages, status, cause, null, List.of(), false);
    }

    public DecisionStatus decisionValidity() {
        if (status != Status.ACCEPTED) {
            return DecisionStatus.NOT_APPLICABLE;
        }
        if (superseded) return DecisionStatus.SUPERSEDED;
        if (decisionSnapshot == null || decisionSnapshot.dependencies().isEmpty()) {
            return DecisionStatus.UNVERIFIED;
        }
        return InvalidationEngine.classify(changedResources);
    }

    public boolean canReuseDecision() {
        return decisionValidity() == DecisionStatus.VALID;
    }

    public int round() {
        return messages.getLast().round();
    }

    public boolean expiredAt(Instant now) {
        return status == Status.OPEN && Duration.between(startedAt, now).compareTo(budget.maxDuration()) >= 0;
    }
}
