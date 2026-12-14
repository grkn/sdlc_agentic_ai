package recovery.planning;

public final class RepeatedStrategyException extends IllegalStateException {
    private final PlanAttempt previous;

    public RepeatedStrategyException(PlanAttempt previous) {
        super("Strategy already failed in this context at plan version " + previous.planVersion()
                + " (attempt " + previous.attemptId() + ")");
        this.previous = previous;
    }

    public PlanAttempt previous() { return previous; }
}
