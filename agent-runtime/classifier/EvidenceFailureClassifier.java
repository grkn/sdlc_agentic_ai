package classifier;

import java.util.List;
import java.util.Objects;

import static classifier.FailureType.*;

public final class EvidenceFailureClassifier implements FailureClassifier {
    @Override
    public FailureClassification classify(FailureContext context) {
        List<String> evidence = context.evidence();
        var expected = context.expected();
        var actual = context.actual();
        if (evidence.contains("Infrastructure unavailable")) {
            return result(context, INFRASTRUCTURE_ERROR, null, 1.0);
        }
        if (expected == null || evidence.contains("Requirement ambiguous")) {
            return result(context, REQUIREMENT_AMBIGUITY, "Product Owner", 1.0);
        }
        if (evidence.contains("Architecture contradicts requirement")) {
            return result(context, ARCHITECTURE_VIOLATION, "Architect", 1.0);
        }
        if (evidence.contains("Test contradicts requirement")) {
            return result(context, TEST_DEFECT, "Tester", 1.0);
        }
        if (actual != null && !Objects.equals(expected, actual)
                && evidence.contains("Requirement specifies " + expected)
                && evidence.contains("Architecture supports " + expected)
                && evidence.contains("Implementation returns " + actual)) {
            return result(context, IMPLEMENTATION_ERROR, "Developer", 1.0);
        }
        return result(context, UNKNOWN, null, 0.0);
    }

    private FailureClassification result(FailureContext context, FailureType type, String agent, double confidence) {
        return new FailureClassification(type, String.join("\n", context.evidence()), agent, confidence);
    }
}
