package reasoning.integration;

import reasoning.domain.*;
import reasoning.domain.ReasoningCandidate.Draft;
import reasoning.domain.SearchState.*;
import java.util.*;

@FunctionalInterface
public interface LlmProviderPort {
    record Request(ReasoningSession session, Work work, List<Parent> parents, Reservation reservation) {}
    record Parent(ReasoningCandidate candidate, EvaluationResult evaluation, String feedback) {}
    record Metered<T>(T value, ReasoningBudget.Usage used) {
        public Metered { Objects.requireNonNull(value); Objects.requireNonNull(used); }
    }
    /** Return one immutable artifact reference. Enforce the reservation limits at the provider. */
    Metered<Draft> generate(Request request);
}
