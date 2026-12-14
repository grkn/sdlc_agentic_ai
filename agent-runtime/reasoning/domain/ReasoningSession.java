package reasoning.domain;

import domain.ContextSnapshot;
import java.time.Instant;
import java.util.*;
import static reasoning.domain.ReasoningBudget.Usage;

public record ReasoningSession(UUID id, Context context, ReasoningBudget budget, Settings settings,
                               String strategy, String strategyFingerprint, Instant started, Origin origin) {
    public record Origin(UUID sessionId, UUID candidateId) {}
    public record Requirements(List<String> functional, List<String> nonFunctional, Set<String> hard,
                               List<String> soft, Set<UUID> decisions, String constraintVersion) {
        public Requirements {
            functional = List.copyOf(functional);
            nonFunctional = List.copyOf(nonFunctional);
            hard = Set.copyOf(hard);
            soft = List.copyOf(soft);
            decisions = Set.copyOf(decisions);
            if (constraintVersion.isBlank()) throw new IllegalArgumentException("Missing constraint version");
        }
    }
    public record Context(String goal, UUID taskEvent, ContextSnapshot snapshot, Requirements requirements,
                          Map<String,String> inputs, String fingerprint) {
        public Context { inputs = Map.copyOf(inputs); }
    }
    public record Problem(boolean complex, boolean composable, double uncertainty, boolean reliableEvaluation,
                          boolean critical, Map<String,Double> successRates) {
        public Problem {
            successRates = Map.copyOf(successRates);
            unit(uncertainty);
            successRates.values().forEach(ReasoningSession::unit);
        }
    }
    public record Settings(String strategy, String model, String policyVersion, String evaluationVersion,
                           String weightVersion, Map<String,Double> weights, boolean pareto,
                           double target, double minImprovement, double exploration, int patience,
                           Usage generation, Usage evaluation, Usage simulation, Problem problem) {
        public Settings {
            weights = Map.copyOf(weights);
            if (strategy.isBlank() || model.isBlank() || policyVersion.isBlank() || evaluationVersion.isBlank()
                    || weightVersion.isBlank() || !Double.isFinite(exploration) || exploration < 0 || patience < 1
                    || weights.values().stream().anyMatch(w -> w < 0 || !Double.isFinite(w))
                    || Math.abs(weights.values().stream().mapToDouble(Double::doubleValue).sum()-1) > 1e-9
                    || generation.llmCalls() < 1 || evaluation.toolCalls() < 1 || simulation == null || problem == null)
                throw new IllegalArgumentException("Invalid search settings or weights");
            unit(target);
            unit(minImprovement);
        }
    }
    public static void unit(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1) throw new IllegalArgumentException("Expected [0,1]");
    }
}
