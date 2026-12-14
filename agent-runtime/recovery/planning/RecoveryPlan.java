package recovery.planning;

import java.time.Instant;
import java.util.*;
import classifier.FailureType;
import recovery.Impact.Severity;

public record RecoveryPlan(UUID id, int version, Instant started, RecoveryBudget budget, long tokens,
                           int attempts, int compensations, Map<UUID, Action> actions, Map<UUID, Receipt> results,
                           boolean escalated) {
    public enum Kind { CANCEL, RECONCILE, COMPENSATE, REVALIDATE, RENEGOTIATE, REPLAN, REEXECUTE, RESUME, HUMAN_REVIEW }
    public enum Status { RUNNING, DONE, RETRY, ALTERNATIVE, WAITING_FOR_HUMAN, MANUAL, ABORTED }
    public record Action(UUID id, Kind kind, UUID subject, Set<UUID> prerequisites, Severity severity, String inputVersion,
                         String strategy) {
        public Action(UUID id, Kind kind, UUID subject, Set<UUID> prerequisites, Severity severity, String inputVersion) {
            this(id, kind, subject, prerequisites, severity, inputVersion, kind.name());
        }

        public Action {
            prerequisites = Set.copyOf(prerequisites);
            Objects.requireNonNull(id);
            Objects.requireNonNull(subject);
            Objects.requireNonNull(kind);
            if (strategy == null) strategy = kind.name(); // Legacy plans predate explicit strategy names.
            if (strategy.isBlank()) throw new IllegalArgumentException("Strategy required");
            Objects.requireNonNull(severity);
            if (inputVersion.isBlank()) throw new IllegalArgumentException("Input version required");
        }
    }
    public record Receipt(UUID attemptId, Status status, FailureType failure, String evidence) {}
    public RecoveryPlan {
        actions = Map.copyOf(actions);
        results = Map.copyOf(results);
    }
    public boolean complete() {
        return !escalated && actions.keySet().stream().allMatch(this::done);
    }
    public boolean done(UUID id) { return results.containsKey(id) && results.get(id).status() == Status.DONE; }
    public boolean expired(Instant now) { return !now.isBefore(started.plus(budget.maxDuration())); }
    public List<Action> ready(Instant now) {
        if (escalated || expired(now) || attempts >= budget.maxRecoveryAttempts()) return List.of();
        return actions.values().stream().filter(a -> {
            var previous = results.get(a.id());
            return (previous == null || previous.status() == Status.RETRY)
                    && a.prerequisites().stream().allMatch(this::done)
                    && (a.kind() != Kind.COMPENSATE || compensations < budget.maxCompensationAttempts());
        }).toList();
    }
}
