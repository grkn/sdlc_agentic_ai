package policy;

import domain.AgentRuntimeState;
import domain.TransitionProposal;

@FunctionalInterface
public interface PolicyEngine {
    PolicyDecision evaluate(
            AgentRuntimeState state,
            TransitionProposal proposal
    );
}
