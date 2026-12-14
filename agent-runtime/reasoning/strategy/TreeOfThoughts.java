package reasoning.strategy;

import reasoning.domain.*;
import reasoning.domain.SearchState.Work;
import java.util.Comparator;

/** Explore higher-scoring parents first within each depth. */
public final class TreeOfThoughts implements SearchStrategy {
    public String name() { return "TREE"; }
    public Work select(SearchState state) {
        return state.frontier.stream().max(Comparator.comparingDouble(w ->
                w.parents().isEmpty() ? 0 : state.node(w.parents().getFirst()).utility())).orElseThrow();
    }
}
