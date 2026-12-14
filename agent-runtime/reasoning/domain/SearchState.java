package reasoning.domain;

import java.time.Instant;
import java.util.*;
import reasoning.domain.ReasoningBudget.Usage;
import reasoning.domain.ReasoningCandidate.Operation;
import reasoning.integration.DecisionAuthorityPort.Decision;

/** A detached journal projection. Only commands committed with the project watermark become visible. */
public final class SearchState {
    public enum Phase { GENERATION, EVALUATION, SIMULATION, SUBMISSION }
    public record Work(Operation operation, List<UUID> parents, int depth, int slot) {
        public Work { parents = List.copyOf(parents); }
    }
    public record Reservation(UUID id, Phase phase, Usage ceiling, Instant deadline) {}
    public ReasoningSession session;
    public List<Work> frontier = new ArrayList<>();
    public List<ReasoningNode> nodes = new ArrayList<>();
    public List<String> failures = new ArrayList<>();
    public Work work;
    public Reservation reserved;
    public Usage consumed = Usage.ZERO;
    public Usage before = Usage.ZERO;
    public int iteration;
    public int stagnant;
    public double highWater;
    public UUID best;
    public UUID current;
    public SearchResult.Termination termination;
    public Decision decision;
    public boolean closed;
    public boolean cancelled;
    public String detail = "";

    public ReasoningNode node(UUID id) {
        return nodes.stream().filter(n -> n.id().equals(id)).findFirst().orElseThrow();
    }
    public Usage remaining() {
        var limit = session.budget().limit();
        if (!limit.covers(consumed)) return Usage.ZERO;
        return limit.minus(consumed).minus(reserved == null ? Usage.ZERO : reserved.ceiling());
    }
    public Instant deadline() { return session.started().plus(session.budget().duration()); }
}
