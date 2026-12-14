package reasoning.optimization;

import context.ContextManager;
import java.util.*;
import reasoning.domain.*;
import reasoning.domain.ReasoningCandidate.Draft;
import recovery.planning.SemanticStrategySimilarity;

/** A domain-specific canonicalizer may provide a semantic hint. Only identical artifacts reuse evidence. */
public record DuplicateDetector(java.util.function.BiPredicate<Draft,Draft> semanticMatch) {
    public DuplicateDetector() { this((a,b) -> a.contentHash().equals(b.contentHash())); }

    /** Use only previously metered embeddings. Similarity never relaxes the exact evaluation cache key. */
    public static DuplicateDetector withEmbeddings(Map<String,float[]> byHash, double threshold) {
        ReasoningSession.unit(threshold);
        var vectors = new HashMap<String,float[]>();
        byHash.forEach((key,values) -> vectors.put(key,values.clone()));
        return new DuplicateDetector((a,b) -> {
            var left = vectors.get(a.contentHash());
            var right = vectors.get(b.contentHash());
            if (left == null || right == null || left.length != right.length) return false;
            double cosine = SemanticStrategySimilarity.cosine(left,right);
            return Double.isFinite(cosine) && SemanticStrategySimilarity.compare(
                    a.rationale(),b.rationale(),cosine).score() >= threshold;
        });
    }
    public String fingerprint(ReasoningSession s, Draft d) {
        var p = s.settings();
        return ContextManager.hash(List.of(s.strategyFingerprint(), s.context().fingerprint(),
                s.context().requirements().constraintVersion(), p.policyVersion(), p.evaluationVersion(),
                p.weightVersion(), p.weights(), d.contentHash(), d.assumptions()));
    }
    public Optional<ReasoningNode> prior(SearchState state, ReasoningNode n) {
        return state.nodes.stream().filter(x -> x != n && x.evaluation != null && x.duplicateOf == null
                && x.candidate.snapshotId().equals(n.candidate.snapshotId())
                && x.candidate.fingerprint().equals(n.candidate.fingerprint()) &&
                (x.evaluation.feasible() || x.evaluation.status() == ReasoningStatus.REJECTED)).findFirst();
    }
    public boolean similar(SearchState state, ReasoningNode n) {
        return state.nodes.stream().anyMatch(other -> other != n &&
                semanticMatch.test(n.candidate.draft(),other.candidate.draft()));
    }
}
