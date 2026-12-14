package reasoning.evaluation;

import java.time.Instant;
import java.util.*;
import reasoning.domain.*;
import reasoning.domain.EvaluationResult.*;
import static reasoning.domain.EvaluationResult.Verdict.*;
import static reasoning.domain.ReasoningStatus.*;

public final class CandidateEvaluator {
    private CandidateEvaluator() {}

    public static EvaluationResult evaluate(ReasoningSession session, ReasoningCandidate candidate,
            Map<String,Check> local, EvidenceCollector.Report report, Instant now) {
        var settings = session.settings();
        var checks = new TreeMap<>(local);
        var verified = new HashSet<String>();
        for (var evidence : report.evidence()) if (evidence.verified()) verified.add(evidence.reference());
        report.checks().forEach((key,check) -> {
            if (check.verdict() == FAIL || (check.verdict() == PASS &&
                    check.references().stream().anyMatch(verified::contains))) {
                checks.merge(key, check, (a,b) -> a.verdict() == FAIL ? a : b);
            } else checks.merge(key, new Check(UNKNOWN,"Verification missing",List.of(),false),
                    (a,b) -> a.verdict() == FAIL ? a : b);
        });
        for (var key : session.context().requirements().hard())
            checks.putIfAbsent(key, new Check(UNKNOWN, "Missing check for " + key, List.of(), false));
        boolean failed = checks.values().stream().anyMatch(c -> c.verdict() == FAIL);
        boolean complete = checks.values().stream().allMatch(c -> c.verdict() == PASS && !c.references().isEmpty())
                && !verified.isEmpty() && report.metrics().keySet().containsAll(settings.weights().keySet())
                && (!settings.problem().critical() || report.evidence().stream().anyMatch(e -> e.source() == Source.INDEPENDENT));
        var status = failed ? REJECTED : complete ? EVALUATED : PENDING_VERIFICATION;
        double score = settings.weights().entrySet().stream()
                .mapToDouble(e -> e.getValue() * report.metrics().getOrDefault(e.getKey(),0.0)).sum();
        return new EvaluationResult(UUID.randomUUID(), candidate.id(), candidate.snapshotId(),
                settings.evaluationVersion(), settings.weightVersion(), checks, report.metrics(), report.evidence(),
                score, status, now);
    }

    public static void apply(ReasoningNode n, EvaluationResult result) {
        n.evaluation = result;
        if (result.feasible()) {
            n.move(FEASIBLE, "Mandatory checks passed");
            n.move(EVALUATED, "Verified metrics");
        } else if (result.status() == REJECTED) {
            var reasons = result.constraints().entrySet().stream().filter(e -> e.getValue().verdict() == FAIL)
                    .map(e -> e.getKey() + " " + e.getValue().reason()).sorted().toList();
            n.move(REJECTED, String.join(", ", reasons));
        } else n.move(PENDING_VERIFICATION, "Missing evidence, checks or metrics");
    }
}
