package reasoning.strategy;

import reasoning.domain.*;
import reasoning.domain.SearchState.Work;
import java.util.*;
import static reasoning.domain.ReasoningCandidate.Operation.*;

public interface SearchStrategy {
    String name();
    default boolean simulates() { return false; }
    default int width(ReasoningSession session) { return session.budget().branching(); }
    default Work select(SearchState state) { return state.frontier.getFirst(); }
    default void feedback(SearchState state, ReasoningNode node, double reward) {}

    default void expand(SearchState state, List<ReasoningNode> level) {
        for (var n : level) {
            boolean repair = n.status == ReasoningStatus.REJECTED;
            if (state.frontier.size() >= state.session.budget().iterations()-state.iteration) break;
            state.frontier.add(new Work(repair ? REPAIR : EXPAND, List.of(n.id()), n.candidate.depth()+1, 0));
        }
    }
}
