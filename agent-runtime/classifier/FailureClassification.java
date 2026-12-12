package classifier;

public record FailureClassification(
        FailureType type,
        String evidence,
        String recommendedAgent,
        double confidence
) {}
