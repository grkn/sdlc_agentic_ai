package reasoning.evaluation;

import reasoning.domain.*;
import reasoning.domain.EvaluationResult.*;
import java.util.Map;

/** Pure local checks. Remote verification belongs to the metered evidence collector. */
@FunctionalInterface
public interface ConstraintValidator {
    Map<String,Check> validate(ReasoningSession session, ReasoningCandidate candidate);
}
