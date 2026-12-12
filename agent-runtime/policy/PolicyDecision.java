package policy;

public record PolicyDecision(
        boolean allowed,
        boolean requiresHumanApproval,
        String reason
) {}
