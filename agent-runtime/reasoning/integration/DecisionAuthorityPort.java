package reasoning.integration;

import reasoning.domain.*;
import negotiation.DecisionAuthority;
import java.util.UUID;

/** Permission to send a proposal and a domain ruling on the proposal are separate decisions. */
public interface DecisionAuthorityPort extends DecisionAuthority {
    enum Decision { APPROVE, REJECT, REQUEST_REVISION, REQUEST_NEGOTIATION, ESCALATE }
    record Proposal(UUID id, ReasoningSession session, ReasoningCandidate candidate, EvaluationResult evaluation) {}
    Decision submit(Proposal proposal);
}
