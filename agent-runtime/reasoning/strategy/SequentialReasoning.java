package reasoning.strategy;

import reasoning.domain.ReasoningSession;

public final class SequentialReasoning implements SearchStrategy {
    public String name() { return "SEQUENTIAL"; }
    public int width(ReasoningSession session) { return 1; }
}
