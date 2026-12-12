package execution;

import domain.TransitionProposal;

@FunctionalInterface
public interface AgentScheduler {
    void schedule(TransitionProposal proposal);
}
