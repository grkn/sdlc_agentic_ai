package reasoning.strategy;

import reasoning.domain.*;
import reasoning.domain.SearchState.Work;
import java.util.*;

/** Each frontier item is an untried edge. Descend through ancestors with open edges using UCT. */
public final class MonteCarloTreeSearch implements SearchStrategy {
    public String name() { return "MCTS"; }
    public boolean simulates() { return true; }

    /** One untried edge per open parent irrespective of the order in which roots were visited. */
    public void expand(SearchState state, List<ReasoningNode> level) {
        for (var node : level) {
            var operation = node.status == ReasoningStatus.REJECTED ?
                    ReasoningCandidate.Operation.REPAIR : ReasoningCandidate.Operation.EXPAND;
            state.frontier.add(new Work(operation,List.of(node.id()),node.candidate.depth()+1,0));
        }
    }

    public static double uct(ReasoningNode n, int parentVisits, double exploration) {
        return n.visits == 0 ? Double.POSITIVE_INFINITY :
                n.average() + exploration * Math.sqrt(Math.log(Math.max(1,parentVisits)) / n.visits);
    }

    public Work select(SearchState state) {
        Set<UUID> open = new HashSet<>();
        for (Work work : state.frontier) {
            if (work.parents().isEmpty()) return work;
            var ids = work.parents();
            while (!ids.isEmpty() && open.add(ids.getFirst())) ids = state.node(ids.getFirst()).candidate.parents();
        }
        List<UUID> path = List.of();
        while (true) {
            var parents = path;
            for (var work : state.frontier) if (work.parents().equals(parents)) return work;
            int visits = parents.isEmpty() ? state.iteration : state.node(parents.getFirst()).visits;
            var child = state.nodes.stream().filter(n -> open.contains(n.id()) && n.candidate.parents().equals(parents))
                    .max(Comparator.comparingDouble(n -> uct(n, visits, state.session.settings().exploration())))
                    .orElseThrow();
            path = List.of(child.id());
        }
    }

    public void feedback(SearchState state, ReasoningNode node, double reward) {
        while (true) {
            node.visits++;
            node.reward += reward;
            if (node.candidate.parents().isEmpty()) return;
            node = state.node(node.candidate.parents().getFirst());
        }
    }
}
