package planner;

import domain.TransitionProposal;
import java.util.List;

public record PlanningResult(
        String planId,
        List<TransitionProposal> proposals,
        String reasoningSummary
) {
    public PlanningResult {
        proposals = List.copyOf(proposals);
    }
}
