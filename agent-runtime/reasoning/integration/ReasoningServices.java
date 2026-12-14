package reasoning.integration;

import java.util.Objects;
import reasoning.evaluation.*;
import reasoning.optimization.DuplicateDetector;
import reasoning.strategy.StrategySelector;

/** Host-owned adapters. Simulation is optional. */
public record ReasoningServices(LlmProviderPort provider, ConstraintValidator validator, EvidenceCollector collector,
                                RewardFunction simulator, DecisionAuthorityPort authority, String policyVersion,
                                StrategySelector strategies, DuplicateDetector duplicates) {
    public ReasoningServices {
        Objects.requireNonNull(provider);
        Objects.requireNonNull(validator);
        Objects.requireNonNull(collector);
        Objects.requireNonNull(authority);
        Objects.requireNonNull(policyVersion);
        Objects.requireNonNull(strategies);
        Objects.requireNonNull(duplicates);
    }
}
