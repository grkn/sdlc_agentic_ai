package reasoning.domain;

import java.time.Instant;
import java.util.*;

public record EvaluationResult(UUID id, UUID candidateId, UUID snapshotId, String evaluationVersion,
                               String weightVersion, Map<String,Check> constraints, Map<String,Double> metrics,
                               List<Evidence> evidence, double utility, ReasoningStatus status, Instant evaluatedAt) {
    public enum Verdict { PASS, FAIL, UNKNOWN }
    public enum Source { UNIT_TEST, INTEGRATION_TEST, SECURITY, STATIC_ANALYSIS, BENCHMARK, SANDBOX,
                         ARCHITECTURE, SEMANTIC, HISTORICAL, SIMULATION, INDEPENDENT }
    public record Check(Verdict verdict, String reason, List<String> references, boolean repairable) {
        public Check {
            Objects.requireNonNull(verdict);
            references = List.copyOf(references);
            if (reason.isBlank() || references.stream().anyMatch(String::isBlank))
                throw new IllegalArgumentException("Invalid constraint report");
        }
    }
    public record Evidence(Source source, String reference) {
        public Evidence {
            Objects.requireNonNull(source);
            if (reference.isBlank()) throw new IllegalArgumentException("Evidence reference required");
        }
        public boolean verified() { return source != Source.SIMULATION && source != Source.SEMANTIC; }
    }
    public EvaluationResult {
        constraints = Map.copyOf(constraints);
        metrics = Map.copyOf(metrics);
        evidence = List.copyOf(evidence);
    }
    public boolean feasible() { return status == ReasoningStatus.EVALUATED; }
}
