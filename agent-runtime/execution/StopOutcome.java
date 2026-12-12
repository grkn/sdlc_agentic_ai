package execution;

/** Point-in-time assessment. REVIEW_EFFECT requires a separate remediation decision. */
public enum StopOutcome {
    CANCELLED, AWAIT_COMPLETION, RECONCILE, VALID, INVALID, REVIEW_EFFECT, COMPENSATED
}
