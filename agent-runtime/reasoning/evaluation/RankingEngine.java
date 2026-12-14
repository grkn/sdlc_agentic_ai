package reasoning.evaluation;

import java.util.*;
import reasoning.domain.*;

public final class RankingEngine {
    private RankingEngine() {}
    public static boolean dominated(ReasoningNode a, List<ReasoningNode> pool, Set<String> objectives) {
        return pool.stream().anyMatch(b -> b.eligible() && objectives.stream().allMatch(k ->
                b.evaluation.metrics().get(k) >= a.evaluation.metrics().get(k)) && objectives.stream().anyMatch(k ->
                b.evaluation.metrics().get(k) > a.evaluation.metrics().get(k)));
    }
    public static List<ReasoningNode> rank(SearchState state) {
        var settings = state.session.settings();
        var pool = state.nodes.stream().filter(ReasoningNode::eligible).toList();
        return pool.stream().filter(n -> !settings.pareto() || !dominated(n,pool,settings.weights().keySet()))
                .sorted(Comparator.comparingDouble(ReasoningNode::utility).reversed()).toList();
    }
}
