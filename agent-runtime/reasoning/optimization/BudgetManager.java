package reasoning.optimization;

import java.util.UUID;
import reasoning.domain.*;
import reasoning.domain.ReasoningBudget.Usage;
import reasoning.domain.SearchState.*;

/** Mutations take effect only in a successful project journal transaction. */
public final class BudgetManager {
    private BudgetManager() {}
    public static boolean reserve(SearchState s, Phase phase, Usage ceiling) {
        if (s.reserved != null) throw new IllegalStateException("Outstanding operation");
        if (!s.remaining().covers(ceiling)) return false;
        s.reserved = new Reservation(UUID.randomUUID(), phase, ceiling, s.deadline());
        return true;
    }
    public static void reconcile(SearchState s, UUID id, Usage actual) {
        var claim = s.reserved;
        if (claim == null || !claim.id().equals(id)) throw new IllegalStateException("Stale operation");
        s.consumed = s.consumed.plus(actual);
        s.reserved = null;
        if (!claim.ceiling().covers(actual)) {
            s.termination = SearchResult.Termination.ESCALATED;
            s.detail = "Provider exceeded the authorized ceiling";
            s.closed = true;
        }
    }
}
