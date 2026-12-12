package planner;

import classifier.FailureClassification;
import domain.AgentRuntimeState;

@FunctionalInterface
public interface Planner {
    /** The failure is null when planning without a previous failure. */
    PlanningResult createPlan(
            AgentRuntimeState state,
            FailureClassification failure
    );
}
