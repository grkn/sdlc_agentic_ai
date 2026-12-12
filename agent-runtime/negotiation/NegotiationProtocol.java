package negotiation;

import java.util.List;
import java.util.Locale;

import static negotiation.NegotiationMessageType.*;

final class NegotiationProtocol {
    private NegotiationProtocol() {}

    static void validate(List<NegotiationMessage> history, NegotiationMessage message) {
        if (history.isEmpty()) {
            if (message.type() != PROPOSAL || message.round() != 1) {
                throw new IllegalArgumentException("A negotiation starts with a round 1 proposal");
            }
            return;
        }
        var last = history.getLast();
        if (!message.decisionId().equals(last.decisionId())) {
            throw new IllegalArgumentException("The negotiation belongs to another decision");
        }
        int round = last.round();
        long expected = message.type() == COUNTER_PROPOSAL ? round + 1L : round;
        if (message.round() != expected) {
            throw new IllegalArgumentException("Invalid negotiation round");
        }
        String argument = normalized(message.argument());
        if (history.stream().anyMatch(previous -> normalized(previous.argument()).equals(argument))) {
            throw new IllegalArgumentException("Repeated argument");
        }

        var current = history.stream().filter(previous -> previous.round() == round).toList();
        boolean author = current.getFirst().senderAgentId().equals(message.senderAgentId());
        boolean contested = current.stream().anyMatch(previous -> previous.type() == OBJECTION);
        switch (message.type()) {
            case PROPOSAL -> throw new IllegalArgumentException("Only one opening proposal is allowed");
            case OBJECTION -> {
                if (author || contested) {
                    throw new IllegalArgumentException("Only one objection from another agent is allowed per round");
                }
            }
            case COUNTER_PROPOSAL -> {
                if (author && !contested) {
                    throw new IllegalArgumentException("The author can revise a proposal only after an objection");
                }
            }
            case EVIDENCE -> {
                if (current.stream().anyMatch(previous -> previous.type() == EVIDENCE
                        && previous.senderAgentId().equals(message.senderAgentId()))) {
                    throw new IllegalArgumentException("Evidence already supplied by this agent in this round");
                }
                if (message.evidenceReferences().stream().allMatch(ref -> history.stream()
                        .anyMatch(previous -> previous.evidenceReferences().contains(ref)))) {
                    throw new IllegalArgumentException("Evidence must introduce a new reference");
                }
            }
            case ACCEPTANCE, REJECTION -> {
                if (current.stream().anyMatch(previous -> previous.type() == ACCEPTANCE
                        && previous.senderAgentId().equals(message.senderAgentId()))) {
                    throw new IllegalArgumentException("Agent has already voted in this round");
                }
                if (author) {
                    throw new IllegalArgumentException("Another agent must accept or reject the proposal");
                }
            }
            case ESCALATION -> { /* Any participant may stop the discussion for review. */ }
        }
    }

    private static String normalized(String argument) {
        return argument.strip().replaceAll("(?U)\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
