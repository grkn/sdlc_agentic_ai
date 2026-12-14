package reasoning.orchestration;

import reasoning.domain.*;
import java.time.Instant;
import static reasoning.domain.SearchResult.Termination.*;

public final class TerminationController {
    private TerminationController() {}
    public static SearchResult.Termination check(SearchState s, Instant now) {
        if (s.cancelled) return CANCELLED;
        if (s.termination != null) return s.termination;
        if (!now.isBefore(s.deadline())) return TIME_LIMIT_REACHED;
        if (s.work != null) return null;
        var settings = s.session.settings();
        if (s.best != null && s.node(s.best).utility() >= settings.target()) return SUCCESS;
        if (s.best != null && s.stagnant >= settings.patience()) return CONVERGED;
        if (s.iteration >= s.session.budget().iterations()) return BUDGET_EXHAUSTED;
        if (s.frontier.isEmpty()) {
            if (s.best != null) return SEARCH_SPACE_EXHAUSTED;
            if (s.nodes.stream().anyMatch(n -> n.status == ReasoningStatus.PENDING_VERIFICATION) ||
                    s.nodes.size() < s.iteration) return ESCALATED;
            return NO_FEASIBLE_CANDIDATE;
        }
        return null;
    }
}
