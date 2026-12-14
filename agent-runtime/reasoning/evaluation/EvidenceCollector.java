package reasoning.evaluation;

import java.util.*;
import reasoning.domain.*;
import reasoning.domain.EvaluationResult.*;
import reasoning.integration.LlmProviderPort.Metered;

@FunctionalInterface
public interface EvidenceCollector {
    record Report(Map<String,Check> checks, Map<String,Double> metrics, List<Evidence> evidence,
                  classifier.FailureContext diagnostic) {
        public Report(Map<String,Check> checks, Map<String,Double> metrics, List<Evidence> evidence) {
            this(checks,metrics,evidence,null);
        }
        public Report {
            checks = Map.copyOf(checks);
            metrics = Map.copyOf(metrics);
            metrics.values().forEach(ReasoningSession::unit);
            evidence = List.copyOf(evidence);
        }
    }
    Metered<Report> collect(ReasoningSession session, ReasoningCandidate candidate, SearchState.Reservation reservation);
}
