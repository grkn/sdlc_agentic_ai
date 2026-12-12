package classifier;

import java.util.List;

public record FailureContext(Object expected, Object actual, List<String> evidence) {
    public FailureContext {
        evidence = List.copyOf(evidence);
    }
}
