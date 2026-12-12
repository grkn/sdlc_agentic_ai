package negotiation;

import java.util.List;

@FunctionalInterface
public interface ConsensusStrategy {
    boolean reached(List<NegotiationMessage> currentRound);

    static ConsensusStrategy approvals(int required) {
        if (required < 1) {
            throw new IllegalArgumentException("At least one approval is required");
        }
        return messages -> messages.stream()
                .filter(message -> message.type() == NegotiationMessageType.ACCEPTANCE)
                .map(NegotiationMessage::senderAgentId).distinct().count() >= required;
    }
}
