package reasoning.optimization;

import java.util.*;
import reasoning.domain.*;
import reasoning.evaluation.RankingEngine;
import static reasoning.domain.ReasoningStatus.*;

public final class PruningEngine {
    private PruningEngine() {}
    public static boolean expandable(SearchState s, ReasoningNode n) {
        if (n.duplicateOf != null || n.status == PENDING_VERIFICATION || n.status == STALE) return false;
        if (n.candidate.depth() >= s.session.budget().maxDepth()) return prune(n,"Depth limit");
        if (n.status == REJECTED) return n.evaluation.constraints().values().stream()
                .filter(c -> c.verdict() == EvaluationResult.Verdict.FAIL).allMatch(EvaluationResult.Check::repairable);
        if (!n.eligible()) return false;
        var settings = s.session.settings();
        if (settings.pareto() && RankingEngine.dominated(n,s.nodes,settings.weights().keySet()))
            return prune(n,"Dominated");
        for (var parent : n.candidate.parents()) {
            var p = s.node(parent);
            if (p.eligible() && n.utility()-p.utility() < settings.minImprovement())
                return prune(n,"Insufficient improvement");
        }
        return true;
    }
    public static boolean prune(ReasoningNode node, String reason) {
        if (node.status != REJECTED) node.move(PRUNED,reason);
        return false;
    }
}
