package domain;

import java.util.UUID;

/** Task and version bind a scheduled action to the state that was evaluated. */
public record TransitionProposal(Agent agent, String action, TaskStatus targetStatus,
                                 UUID taskId, long stateVersion) {
    public TransitionProposal(Agent agent, String action, TaskStatus targetStatus) {
        this(agent, action, targetStatus, null, 0);
    }

    public TransitionProposal forState(AgentRuntimeState state) {
        return new TransitionProposal(agent, action, targetStatus, state.taskId(), state.agentState().version());
    }
}
