package classifier;

import domain.Agent;

@FunctionalInterface
public interface FailureClassifier {
    FailureClassification classify(
            FailureContext context
    );

    /** Recommends an agent based on the classification and its supporting evidence. */
    @FunctionalInterface
    interface ResponsibilityAttribution {
        Agent recommend(FailureClassification classification);
    }
}
