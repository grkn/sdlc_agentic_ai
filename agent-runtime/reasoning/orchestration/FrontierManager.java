package reasoning.orchestration;

import java.util.*;
import reasoning.domain.*;
import reasoning.strategy.*;
import reasoning.optimization.PruningEngine;
import static reasoning.domain.ReasoningCandidate.Operation.*;

public final class FrontierManager {
    private FrontierManager() {}
    public static void initialize(SearchState s, SearchStrategy strategy) {
        if (strategy.width(s.session) < 1) throw new IllegalArgumentException("Empty strategy");
        s.frontier.add(new SearchState.Work(GENERATE,List.of(),0,0));
    }

    public static void update(SearchState s, SearchStrategy strategy, ReasoningNode last) {
        // Keep one pending slot per parent. A wide branch cannot occupy the entire beam.
        var w = s.work;
        int widthLimit = Math.min(strategy.width(s.session),s.session.budget().branching());
        if ((w.operation() == GENERATE || w.operation() == EXPAND) && w.slot()+1 < widthLimit &&
                s.iteration < s.session.budget().iterations())
            s.frontier.add(new SearchState.Work(w.operation(),w.parents(),w.depth(),w.slot()+1));
        if (!strategy.simulates() && !s.frontier.isEmpty()) return;
        var level = s.nodes.stream().filter(n -> strategy.simulates() ? n == last : n.candidate.depth() == s.work.depth())
                .filter(n -> PruningEngine.expandable(s,n))
                .sorted(Comparator.comparingDouble(ReasoningNode::utility).reversed()).toList();
        int width = Math.min(level.size(),s.session.budget().beamWidth());
        for (var n : level.subList(width,level.size())) PruningEngine.prune(n,"Beam width");
        strategy.expand(s,level.subList(0,width));
        if (s.frontier.size() > (long)s.session.budget().iterations() + s.session.budget().branching()) {
            s.detail = "Frontier growth exceeded configured iterations";
            s.termination = SearchResult.Termination.ESCALATED;
        }
    }

    public static SearchState.Work take(SearchState s, SearchStrategy strategy) {
        var w = strategy.select(s);
        if (!s.frontier.remove(w) || w.depth() < 0 || w.depth() > s.session.budget().maxDepth() ||
                w.slot() < 0 || w.slot() >= s.session.budget().branching() ||
                w.parents().stream().anyMatch(id -> s.node(id).candidate.depth() >= w.depth()))
            throw new IllegalStateException("Invalid expansion");
        w.parents().forEach(id -> s.node(id).expansions++);
        return w;
    }
}
