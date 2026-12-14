package recovery.planning;

import classifier.FailureType;
import recovery.Journal;
import java.time.Instant;
import java.util.*;
import static recovery.planning.RecoveryPlan.*;

/** One durable observation per action delivery, including progress boundaries. */
public final class FailureMemory {
    public record Entry(UUID planId, int version, UUID actionId, UUID deliveryId, String context,
                        String strategy, FailureType failure, String signature, List<String> evidence,
                        LoopDetector.Signal signal, Instant recordedAt) {
        public Entry { evidence = List.copyOf(evidence); }
    }

    private final Journal journal;

    public FailureMemory(Journal journal) { this.journal = journal; }

    public List<Entry> history(UUID id) {
        return journal.all(Entry.class).filter(e -> e.planId().equals(id)).toList();
    }

    private static List<Entry> recent(List<Entry> history, String context) {
        var recent = new ArrayList<Entry>();
        for (var e : history.reversed()) {
            if (!context.equals(e.context())) continue;
            if (e.failure() == null) break;
            if (e.failure() == FailureType.IMPLEMENTATION_ERROR || e.failure() == FailureType.TEST_DEFECT)
                recent.add(e);
        }
        return recent;
    }

    public static String context(Map<UUID,Action> actions, UUID key) {
        var branch = new HashMap<UUID,Action>();
        var pending = new ArrayDeque<UUID>();
        pending.add(key);
        while (!pending.isEmpty()) {
            var id = pending.remove();
            var action = actions.get(id);
            if (branch.containsKey(id)) continue;
            // Ignore the candidate method but retain the upstream strategies and inputs.
            var method = id.equals(key) ? "candidate" : SemanticStrategySimilarity.canonical(action.strategy());
            branch.put(id, new Action(id, action.kind(), action.subject(), action.prerequisites(),
                    action.severity(), action.inputVersion(), method));
            pending.addAll(action.prerequisites());
        }
        var fingerprints = PlanFingerprints.of(branch);
        return fingerprints.strategy() + "/" + fingerprints.context();
    }

    public record Review(UUID planId, int version, UUID actionId, UUID failedDelivery,
                         SemanticStrategySimilarity.Match match) {}

    Map<UUID,Review> check(RecoveryPlan previous, Map<UUID,Action> proposed, Map<UUID,Receipt> retained,
               List<PlanAttempt> attempts, RecoveryPlanner.Policy policy) {
        var history = history(previous.id());
        if (history.isEmpty()) return Map.of();
        var reviews = new HashMap<UUID,Review>();
        for (var old : previous.results().entrySet()) {
            if (old.getValue().status() != Status.WAITING_FOR_HUMAN || retained.containsKey(old.getKey())) continue;
            if (history.stream().anyMatch(e -> e.deliveryId().equals(old.getValue().attemptId())
                    && e.signal() != LoopDetector.Signal.NONE))
                throw new IllegalStateException("Resolve the planning loop before replacing this action");
        }
        for (var a : proposed.values()) {
            if (retained.containsKey(a.id())) continue;
            var relevant = recent(history, context(proposed, a.id()));
            if (relevant.isEmpty()) continue;
            var candidates = new HashSet<String>();
            for (var failure : relevant) candidates.add(failure.strategy());
            var scores = journal.similarities(a.strategy(), candidates);
            for (var failure : relevant) {
                var match = SemanticStrategySimilarity.compare(a.strategy(), failure.strategy(), scores.get(failure.strategy()));
                if (match.equivalent()) {
                    var prior = attempts.reversed().stream().filter(p -> p.planVersion() == failure.version()).findFirst();
                    if (prior.isPresent()) throw new RepeatedStrategyException(prior.get());
                    throw new IllegalStateException("Previously failed action delivery " + failure.deliveryId());
                }
                if (policy.requiresReview(a, failure, match) && (!reviews.containsKey(a.id())
                        || reviews.get(a.id()).match().score() < match.score())) {
                    reviews.put(a.id(), new Review(previous.id(), previous.version()+1, a.id(), failure.deliveryId(), match));
                }
            }
        }
        return Map.copyOf(reviews);
    }

    LoopDetector.Signal observe(RecoveryPlan plan, UUID key, Receipt receipt, List<String> evidence) {
        var action = plan.actions().get(key);
        var context = context(plan.actions(), key);
        var type = receipt.failure();
        var signature = type == null ? null : PlanFingerprints.failure(type, action, receipt.evidence());
        var signal = LoopDetector.Signal.NONE;
        if (receipt.status() == Status.ALTERNATIVE) {
            var signatures = new ArrayList<String>();
            for (var old : recent(history(plan.id()), context).reversed()) signatures.add(old.signature());
            signatures.add(signature);
            signal = LoopDetector.detect(signatures);
        }
        var entry = new Entry(plan.id(), plan.version(), key, receipt.attemptId(), context, action.strategy(),
                type, signature, evidence, signal, journal.now());
        journal.put(UUID.randomUUID(), signal != LoopDetector.Signal.NONE ? "PLANNING_LOOP_DETECTED"
                : type == null ? "ACTION_PROGRESS_RECORDED" : "ACTION_FAILURE_RECORDED", entry);
        return signal;
    }
}
