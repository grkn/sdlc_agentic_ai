package recovery.planning;

import classifier.FailureType;
import recovery.Journal;
import java.util.*;
import static recovery.planning.AttemptOutcome.*;

/** A plan run spans multiple claims. Receipt IDs still identify individual action deliveries. */
public final class AttemptHistory {
    private final Journal journal;

    public AttemptHistory(Journal journal) { this.journal = journal; }

    public List<PlanAttempt> forPlan(UUID planId) {
        return journal.all(PlanAttempt.class).filter(a -> a.planId().equals(planId)).toList();
    }

    public Optional<PlanAttempt> previousFailure(UUID planId, PlanFingerprints candidate) {
        return forPlan(planId).reversed().stream().filter(a -> a.outcome() == FAILED
                && a.strategyFingerprint().equals(candidate.strategy())
                && a.contextFingerprint().equals(candidate.context())).findFirst();
    }

    private Optional<PlanAttempt> active(RecoveryPlan plan) {
        return forPlan(plan.id()).reversed().stream()
                .filter(a -> a.planVersion() == plan.version() && a.outcome() == RUNNING).findFirst();
    }

    void start(RecoveryPlan plan) {
        if (active(plan).isPresent()) return;
        var fingerprints = PlanFingerprints.of(plan.actions());
        var id = UUID.randomUUID();
        journal.put(id, "PLAN_ATTEMPT_STARTED", new PlanAttempt(id, plan.id(), plan.version(),
                fingerprints.strategy(), fingerprints.context(), null, List.of(), RUNNING, journal.now()));
    }

    void close(RecoveryPlan plan, AttemptOutcome outcome) {
        active(plan).ifPresent(a -> update(a, outcome, a.failureSignature(), List.of()));
    }

    void record(RecoveryPlan plan, UUID key, FailureType failure, String diagnostic, List<String> references) {
        var current = active(plan);
        if (current.isEmpty()) return;
        var receipt = plan.results().get(key);
        String signature = failure == null ? current.get().failureSignature()
                : PlanFingerprints.failure(failure, plan.actions().get(key), diagnostic);
        var outcome = RUNNING;
        if (plan.complete()) outcome = SUCCEEDED;
        else if (failure != null && receipt.status() == RecoveryPlan.Status.ALTERNATIVE) outcome = FAILED;
        else if (plan.escalated()) outcome = ESCALATED;
        update(current.get(), outcome, signature, references);
    }

    private void update(PlanAttempt a, AttemptOutcome outcome, String signature, List<String> references) {
        var evidence = new LinkedHashSet<>(a.evidenceReferences());
        evidence.addAll(references);
        journal.put(a.attemptId(), "PLAN_ATTEMPT_" + outcome, new PlanAttempt(a.attemptId(), a.planId(),
                a.planVersion(), a.strategyFingerprint(), a.contextFingerprint(), signature,
                List.copyOf(evidence), outcome, a.createdAt()));
    }
}
