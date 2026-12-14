package classifier;

public record FailureClassification(
        FailureType type,
        String evidence,
        String recommendedAgent,
        double confidence
) {
    public static FailureClassification fromEvent(domain.AgentEvent event) {
        if (event.type() != domain.EventType.FAILURE_CLASSIFIED)
            throw new IllegalArgumentException("Expected a classification event");
        var data = event.payload();
        return new FailureClassification(FailureType.valueOf(data.required("type").asText()),
                data.required("evidence").asText(), data.required("recommendedAgent").asText(),
                data.required("confidence").doubleValue());
    }
}
