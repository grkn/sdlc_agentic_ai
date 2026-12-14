package reasoning.evaluation;

import reasoning.domain.*;
import reasoning.integration.LlmProviderPort.Metered;

@FunctionalInterface
public interface RewardFunction {
    record Simulation(double reward, String reference) {
        public Simulation {
            ReasoningSession.unit(reward);
            if (reference.isBlank()) throw new IllegalArgumentException("Missing simulation reference");
        }
    }
    Metered<Simulation> simulate(ReasoningSession session, ReasoningCandidate candidate, SearchState.Reservation reservation);
}
