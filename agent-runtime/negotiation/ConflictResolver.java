package negotiation;

import negotiation.NegotiationSession.Status;

@FunctionalInterface
public interface ConflictResolver {
    enum Cause { ROUND_LIMIT, TOKEN_LIMIT, TIMEOUT }

    /** An exhausted budget may only lead to rejection or escalation. */
    Status resolve(NegotiationSession session, Cause cause);
}
