package negotiation;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record NegotiationMessage(
        UUID messageId,
        UUID negotiationId,
        String senderAgentId,
        UUID decisionId,
        NegotiationMessageType type,
        String argument,
        List<String> evidenceReferences,
        int round,
        Instant createdAt
) {
    public NegotiationMessage {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(negotiationId, "negotiationId");
        Objects.requireNonNull(decisionId, "decisionId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(createdAt, "createdAt");
        if (senderAgentId == null || senderAgentId.isBlank() || round < 1) {
            throw new IllegalArgumentException("A sender and a positive round are required");
        }
        if (argument == null || argument.isBlank() || argument.length() > 2048) {
            throw new IllegalArgumentException("An argument must contain 1 to 2048 characters");
        }
        evidenceReferences = List.copyOf(evidenceReferences);
        if (evidenceReferences.size() > 8
                || evidenceReferences.stream().anyMatch(ref -> ref.isBlank() || ref.length() > 256)
                || new HashSet<>(evidenceReferences).size() != evidenceReferences.size()) {
            throw new IllegalArgumentException("Provide at most 8 distinct references of 1 to 256 characters");
        }
        if (type == NegotiationMessageType.EVIDENCE && evidenceReferences.isEmpty()) {
            throw new IllegalArgumentException("An evidence message requires a reference");
        }
    }
}
