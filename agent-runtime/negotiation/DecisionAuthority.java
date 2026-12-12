package negotiation;

import domain.Agent;

/** Additional per-decision permissions after the runtime verifies the registered sender. */
@FunctionalInterface
public interface DecisionAuthority {
    boolean permits(Agent sender, NegotiationMessage message);
}
