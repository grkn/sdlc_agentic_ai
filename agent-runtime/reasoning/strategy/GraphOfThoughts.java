package reasoning.strategy;

import reasoning.domain.*;
import reasoning.domain.SearchState.Work;
import java.util.*;
import static reasoning.domain.ReasoningCandidate.Operation.MERGE;

public final class GraphOfThoughts implements SearchStrategy {
    public String name() { return "GRAPH"; }
    public void expand(SearchState state, List<ReasoningNode> level) {
        var feasible = level.stream().filter(ReasoningNode::eligible).toList();
        if (feasible.size() >= 2) {
            var a = feasible.getFirst();
            for (var b : feasible.subList(1, feasible.size())) {
                var assumptions = a.candidate.draft().assumptions();
                if (b.candidate.draft().assumptions().entrySet().stream().noneMatch(e ->
                        assumptions.containsKey(e.getKey()) && !assumptions.get(e.getKey()).equals(e.getValue()))) {
                    state.frontier.add(new Work(MERGE, List.of(a.id(), b.id()), a.candidate.depth()+1, 0));
                    break;
                }
            }
        }
        SearchStrategy.super.expand(state, level);
    }
}
