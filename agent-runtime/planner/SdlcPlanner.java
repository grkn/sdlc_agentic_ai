package planner;

import agents.AgentRegistry;
import classifier.FailureClassification;
import domain.Action;
import domain.AgentRuntimeState;
import domain.TransitionProposal;
import java.util.List;

import static domain.Action.*;

public final class SdlcPlanner implements Planner {
    private final AgentRegistry agents;

    public SdlcPlanner(AgentRegistry agents) {
        this.agents = agents;
    }

    @Override
    public PlanningResult createPlan(AgentRuntimeState state, FailureClassification failure) {
        String id = state.taskId() + "-" + state.agentState().version();
        Action next = failure == null ? nextAction(state) : switch (failure.type()) {
            case IMPLEMENTATION_ERROR -> REWORK;
            case REQUIREMENT_AMBIGUITY -> DEFINE_REQUIREMENT;
            case ARCHITECTURE_VIOLATION -> DESIGN;
            case TEST_DEFECT -> TEST;
            case UNKNOWN, INFRASTRUCTURE_ERROR -> null;
        };
        if (next == null) {
            return new PlanningResult(id, List.of(), "No safe automatic action");
        }
        var proposal = new TransitionProposal(agents.forAction(next), next.name(), next.target()).forState(state);
        return new PlanningResult(id, List.of(proposal), next.role() + " performs " + next);
    }

    private Action nextAction(AgentRuntimeState state) {
        return switch (state.lastEvent().type()) {
            case TASK_CREATED -> DEFINE_REQUIREMENT;
            case REQUIREMENT_DEFINED -> DESIGN;
            case DESIGN_COMPLETED -> IMPLEMENT;
            case CODE_GENERATED -> TEST;
            default -> null;
        };
    }
}
