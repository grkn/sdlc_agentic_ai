package reasoning.strategy;

import reasoning.domain.*;
import reasoning.domain.SearchState.Work;
import java.util.List;

/** A level-wise strategy decorator. Ranking is supplied by the frontier manager. */
public record BeamSearch(SearchStrategy delegate) implements SearchStrategy {
    public BeamSearch {
        if (delegate.simulates()) throw new IllegalArgumentException("Beam needs level-wise expansion");
    }
    public String name() { return "BEAM_" + delegate.name(); }
    public int width(ReasoningSession session) { return delegate.width(session); }
    public Work select(SearchState state) { return delegate.select(state); }
    public void expand(SearchState state, List<ReasoningNode> level) {
        delegate.expand(state, level.subList(0, Math.min(state.session.budget().beamWidth(), level.size())));
    }
}
