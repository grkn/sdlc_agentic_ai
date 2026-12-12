package policy;

import domain.Action;
import domain.AgentRuntimeState;
import domain.EventType;
import domain.TaskStatus;
import domain.TransitionProposal;

public final class SdlcPolicyEngine implements PolicyEngine {
    private final int maxReworks;

    public SdlcPolicyEngine(int maxReworks) {
        if (maxReworks < 0) {
            throw new IllegalArgumentException("Negative retry limit");
        }
        this.maxReworks = maxReworks;
    }

    @Override
    public PolicyDecision evaluate(AgentRuntimeState state, TransitionProposal proposal) {
        if (!state.taskId().equals(proposal.taskId()) || state.agentState().version() != proposal.stateVersion()) {
            return deny("Proposal belongs to another task or state version");
        }
        if (state.agentState().status() == TaskStatus.COMPLETED) {
            return deny("Task already completed");
        }
        Action action;
        try {
            action = Action.valueOf(proposal.action());
        } catch (IllegalArgumentException e) {
            return deny("Unsupported action");
        }
        if (!action.role().equals(proposal.agent().getName()) || action.target() != proposal.targetStatus()) {
            return deny("Role or target status is not permitted for " + action);
        }
        if (action == Action.REWORK && state.agentState().retryCount() >= maxReworks) {
            return deny("Rework limit reached");
        }
        if (state.lastEvent() == null) {
            return deny("Task has not been created");
        }
        if (state.lastEvent().type() == EventType.FAILURE_CLASSIFIED) {
            if (!action.role().equals(state.lastEvent().payload().path("recommendedAgent").asText())) {
                return deny("Role does not match the classification");
            }
            if (action != Action.REWORK) {
                return new PolicyDecision(true, true, "Review the change to the acceptance contract");
            }
            if (!"IMPLEMENTATION_ERROR".equals(state.lastEvent().payload().path("type").asText())) {
                return deny("Rework requires an implementation error");
            }
        } else if (!permittedAfter(state, action)) {
            return deny("Invalid workflow transition");
        }
        return new PolicyDecision(true, false, "Permitted for " + action.role());
    }

    private boolean permittedAfter(AgentRuntimeState state, Action action) {
        var last = state.lastEvent();
        return switch (action) {
            case DEFINE_REQUIREMENT -> last.type() == EventType.TASK_CREATED;
            case DESIGN -> last.type() == EventType.REQUIREMENT_DEFINED;
            case IMPLEMENT -> last.type() == EventType.DESIGN_COMPLETED;
            case TEST -> last.type() == EventType.CODE_GENERATED;
            case REWORK -> false;
        };
    }

    private PolicyDecision deny(String reason) {
        return new PolicyDecision(false, false, reason);
    }
}
