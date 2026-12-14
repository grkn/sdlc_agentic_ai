package reasoning.domain;

import java.util.*;
import static reasoning.domain.ReasoningStatus.*;

/** Candidate content is immutable. The node carries lifecycle and exploration metadata. */
public final class ReasoningNode {
    public ReasoningCandidate candidate;
    public ReasoningStatus status = GENERATED;
    public List<ReasoningStatus> lifecycle = new ArrayList<>(List.of(GENERATED));
    public EvaluationResult evaluation;
    public UUID duplicateOf;
    public boolean similar;
    public String reason = "";
    public int visits;
    public double reward;
    public Double simulation;
    public String simulationReference;
    public int expansions;

    public ReasoningNode() {}
    public ReasoningNode(ReasoningCandidate candidate) { this.candidate = candidate; }
    public UUID id() { return candidate.id(); }
    public void move(ReasoningStatus next, String detail) {
        status = next;
        lifecycle.add(next);
        reason = detail;
    }
    public double average() { return visits == 0 ? 0 : reward / visits; }
    public double utility() { return evaluation == null ? 0 : evaluation.utility(); }
    public boolean eligible() {
        return evaluation != null && evaluation.feasible() && duplicateOf == null && switch (status) {
            case EVALUATED, RANKED, PRUNED, SELECTED, PROPOSED -> true;
            default -> false;
        };
    }
}
