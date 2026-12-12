package decision;

/** Current usability of a decision, independent of the historical negotiation outcome. */
public enum DecisionStatus {
    NOT_APPLICABLE,
    UNVERIFIED,
    VALID,
    STALE,
    IMPACTED,
    UNDER_REVIEW,
    SUPERSEDED,
    INVALIDATED
}
