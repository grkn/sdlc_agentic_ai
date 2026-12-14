package reasoning.domain;

import java.util.UUID;
import classifier.FailureClassification;
import reasoning.domain.ReasoningBudget.Usage;

public record ReasoningHistory(UUID sessionId, int attempt, String strategyFingerprint, String contextFingerprint,
                               String candidateFingerprint, UUID candidateId, UUID duplicateOf, boolean similar,
                               String failureSignature, FailureClassification failure, String reason,
                               EvaluationResult evaluation, Usage spent) {}
