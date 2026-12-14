package reasoning.domain;

import java.util.*;
import reasoning.integration.DecisionAuthorityPort.Decision;
import reasoning.domain.ReasoningBudget.Usage;

public record SearchResult(ReasoningSession session, ReasoningNode selected, List<ReasoningNode> alternatives,
                           List<ReasoningNode> rejected, List<ReasoningNode> graph, Usage consumed, Usage remaining,
                           Termination reason, Decision decision) {
    public enum Termination { SUCCESS, CONVERGED, BUDGET_EXHAUSTED, TIME_LIMIT_REACHED, SEARCH_SPACE_EXHAUSTED,
                              NO_FEASIBLE_CANDIDATE, STALE_CONTEXT, ESCALATED, CANCELLED }
    public boolean hasVerifiedCandidate() { return selected != null && selected.eligible(); }
}
