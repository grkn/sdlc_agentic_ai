package reasoning.orchestration;

import classifier.*;
import context.ContextManager;
import reasoning.domain.*;
import reasoning.persistence.ReasoningHistoryRepository;
import recovery.Journal;
import recovery.planning.LoopDetector;
import java.util.*;
import static reasoning.domain.ReasoningStatus.*;

public record ReasoningFailureDetector(FailureClassifier classifier) {
    public void observe(Journal j, SearchState s, ReasoningNode n, boolean similar, String error, FailureContext diagnostic) {
        var session = s.session;
        var evaluation = n == null ? null : n.evaluation;
        String reason = error != null ? error : n.reason;
        FailureClassification classification = null;
        String signature = null;
        if (error != null || n.duplicateOf != null || n.status == REJECTED || n.status == PENDING_VERIFICATION) {
            var evidence = new ArrayList<String>();
            evidence.add(reason);
            if (evaluation != null) evaluation.constraints().values().forEach(check -> evidence.add(check.reason()));
            if (error != null) evidence.add("Infrastructure unavailable");
            classification = classifier.classify(diagnostic == null ?
                    new FailureContext("verified candidate",reason,evidence) : diagnostic);
            signature = ContextManager.hash(List.of(session.strategyFingerprint(),session.context().fingerprint(),
                    classification.type(),reason));
            s.failures.add(signature);
            var loop = LoopDetector.detect(s.failures);
            if (loop != LoopDetector.Signal.NONE || classification.type() == FailureType.REQUIREMENT_AMBIGUITY ||
                    classification.type() == FailureType.ARCHITECTURE_VIOLATION) {
                s.detail = loop == LoopDetector.Signal.NONE ? classification.type().name() : loop.name();
                s.termination = SearchResult.Termination.ESCALATED;
            }
        } else s.failures.clear();
        new ReasoningHistoryRepository(j).append(new ReasoningHistory(session.id(),s.iteration,
                session.strategyFingerprint(),session.context().fingerprint(),n == null ? null : n.candidate.fingerprint(),
                n == null ? null : n.id(),n == null ? null : n.duplicateOf,similar,signature,classification,
                reason,evaluation,s.consumed.minus(s.before)));
    }
}
