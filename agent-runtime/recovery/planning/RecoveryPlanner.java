package recovery.planning;

import classifier.FailureType;
import classifier.FailureClassification;
import recovery.*;
import java.util.*;
import static recovery.planning.RecoveryPlan.*;

/** Model suggestions are additive. They cannot replace required actions or bypass policy. */
public final class RecoveryPlanner {
    public record Proposal(List<Action> additions, long tokens) {
        public Proposal {
            additions = List.copyOf(additions);
            if (tokens < 0) throw new IllegalArgumentException("Negative token count");
        }
        public static Proposal none() { return new Proposal(List.of(), 0); }
    }
    @FunctionalInterface public interface Model {
        Proposal suggest(List<Action> mandatory, long remainingTokens);
        default Proposal suggest(List<Action> mandatory, long remainingTokens, List<PlanAttempt> attempts,
                                 List<FailureMemory.Entry> observations) {
            return suggest(mandatory, remainingTokens, attempts);
        }
        default Proposal suggest(List<Action> mandatory, long remainingTokens, List<PlanAttempt> history) {
            return suggest(mandatory, remainingTokens);
        }
    }
    @FunctionalInterface public interface Policy {
        boolean allows(Action action);
        default boolean requiresReview(Action action, FailureMemory.Entry failure, SemanticStrategySimilarity.Match match) {
            return match.score() >= 0.72 || match.cosine() >= 0.85;
        }
    }
    private final Journal j;
    private final AttemptHistory attempts;
    private final FailureMemory memory;

    public List<PlanAttempt> history(UUID id) { return attempts.forPlan(id); }
    private final Policy policy;
    private final Model model;

    public RecoveryPlanner(Journal j, Policy policy, Model model) {
        this.j = j;
        attempts = new AttemptHistory(j);
        memory = new FailureMemory(j);
        this.policy = Objects.requireNonNull(policy);
        this.model = Objects.requireNonNull(model);
    }

    public RecoveryPlan plan(UUID id, RecoveryBudget budget, List<Action> mandatory) {
        return plan(id, budget, mandatory, true);
    }

    private RecoveryPlan plan(UUID id, RecoveryBudget budget, List<Action> mandatory, boolean suggest) {
        var previous = j.find(id, RecoveryPlan.class).orElse(null);
        if (previous != null) {
            budget = previous.budget();
            if (previous.escalated() || previous.expired(j.now()) || previous.version() > budget.maxReplans())
                return escalate(previous);
        }
        long used = previous == null ? 0 : previous.tokens();
        long remaining = budget.maxTokens()-used;
        Proposal proposal = !suggest || remaining == 0 ? Proposal.none() : model.suggest(List.copyOf(mandatory), remaining, history(id), memory.history(id));
        var actions = new LinkedHashMap<UUID, Action>();
        boolean over = proposal.tokens() > remaining;
        var proposed = new ArrayList<>(mandatory);
        if (!over) proposed.addAll(proposal.additions());
        for (var a : proposed) {
            if (!policy.allows(a)) throw new SecurityException("Disallowed recovery action " + a.id());
            if (actions.putIfAbsent(a.id(), a) != null) throw new IllegalArgumentException("Duplicate action ID");
        }
        if (actions.isEmpty()) throw new IllegalArgumentException("Empty recovery plan");
        var fingerprints = PlanFingerprints.of(actions);
        attempts.previousFailure(id, fingerprints).ifPresent(failed -> { throw new RepeatedStrategyException(failed); });
        Map<UUID, Receipt> retained = previous == null ? Map.of() : new ReplanningEngine().retain(previous, actions);
        var methods = new HashSet<String>();
        actions.values().forEach(a -> methods.add(a.strategy()));
        j.indexStrategies(methods);
        var reviews = previous == null ? Map.<UUID,FailureMemory.Review>of()
                : memory.check(previous, actions, retained, history(id), policy);
        var receipts = new HashMap<>(retained);
        for (var review : reviews.values()) {
            var request = UUID.randomUUID();
            j.put(request, "STRATEGY_REVIEW_REQUESTED", review);
            receipts.put(review.actionId(), new Receipt(request, Status.WAITING_FOR_HUMAN, null,
                    "Similar failed strategy: " + review.failedDelivery()));
        }
        var next = new RecoveryPlan(id, previous == null ? 1 : previous.version()+1,
                previous == null ? j.now() : previous.started(), budget, Math.addExact(used, proposal.tokens()),
                previous == null ? 0 : previous.attempts(), previous == null ? 0 : previous.compensations(), actions,
                receipts, over);
        if (previous != null) attempts.close(previous, AttemptOutcome.SUPERSEDED);
        if (next.results().values().stream().anyMatch(r -> r.status() == Status.RUNNING)) attempts.start(next);
        j.put(id, over ? "RECOVERY_ESCALATED" : "RECOVERY_PLANNED", next);
        return next;
    }

    /** Commit returned claims before dispatch. Distinct ready branches can run concurrently. */
    public RecoveryPlan claim(UUID id, Set<UUID> batch) {
        var p = j.require(id, RecoveryPlan.class);
        if (batch.isEmpty()) throw new IllegalArgumentException("Empty claim");
        if (p.escalated() || p.expired(j.now()) || batch.size() > p.budget().maxRecoveryAttempts()-p.attempts())
            return escalate(p);
        var ready = p.ready(j.now());
        int count = p.compensations();
        var receipts = new HashMap<>(p.results());
        for (var key : batch) {
            var a = p.actions().get(key);
            if (a == null) throw new IllegalArgumentException("Unknown action");
            if (a.kind() == Kind.COMPENSATE && ++count > p.budget().maxCompensationAttempts()) return escalate(p);
            if (!ready.contains(a) || !policy.allows(a)) throw new IllegalStateException("Recovery action unavailable");
            if (a.kind() == Kind.RESUME || a.kind() == Kind.REEXECUTE) {
                if (!new Hierarchy(j).holds(a.subject()).isEmpty()) throw new IllegalStateException("Suspended");
            }
            receipts.put(key, new Receipt(UUID.randomUUID(), a.kind() == Kind.HUMAN_REVIEW
                    ? Status.WAITING_FOR_HUMAN : Status.RUNNING, null, ""));
        }
        attempts.start(p);
        return save(p, receipts, p.attempts()+batch.size(), count, false, "RECOVERY_ACTIONS_CLAIMED");
    }

    public RecoveryPlan finish(UUID id, UUID key, UUID attempt, FailureType failure, String evidence) {
        return finish(id, key, attempt, failure, evidence, List.of(evidence));
    }

    public RecoveryPlan finish(UUID id, UUID key, UUID attempt, FailureType failure, String evidence, List<String> references) {
        references = List.copyOf(references);
        var p = j.require(id, RecoveryPlan.class);
        var receipt = p.results().get(key);
        if (receipt == null || !receipt.attemptId().equals(attempt)) throw new IllegalStateException("Stale attempt");
        if (receipt.status() != Status.RUNNING) {
            if (receipt.failure() == failure && receipt.evidence().equals(evidence)) return p;
            throw new IllegalStateException("Attempt already closed");
        }
        var status = failure == null ? Status.DONE : strategy(failure, p.actions().get(key).severity());
        if (evidence.isBlank()) throw new IllegalArgumentException("Evidence required");
        var observation = new Receipt(attempt, status, failure, evidence);
        var signal = memory.observe(p, key, observation, references);
        var next = record(p, key, signal == LoopDetector.Signal.NONE ? observation :
                new Receipt(attempt, Status.WAITING_FOR_HUMAN, failure, evidence));
        attempts.record(next, key, failure, evidence, references);
        return next;
    }

    public record FailureRoute(UUID planId, UUID actionId, UUID deliveryId, FailureClassification diagnosis,
                               Set<UUID> affected, int fromVersion, int toVersion, String outcome) {}

    /** A raw diagnostic opts into automatic routing. Record the receipt and revision in one journal commit. */
    public RecoveryPlan finishClassified(UUID id, UUID key, UUID attempt, FailureClassification diagnosis,
                                         String evidence, List<String> references) {
        var routeId = Journal.key("failure-route/" + attempt);
        var prior = j.find(routeId, FailureRoute.class);
        if (prior.isPresent()) {
            var route = prior.get();
            if (!route.planId().equals(id) || !route.actionId().equals(key) || !route.diagnosis().equals(diagnosis))
                throw new IllegalStateException("Conflicting failure delivery");
            return j.require(id, RecoveryPlan.class);
        }
        var failed = finish(id, key, attempt, diagnosis.type(), evidence, references);
        var next = failed;
        var action = failed.actions().get(key);
        var status = failed.results().get(key).status();
        String outcome = status.name();
        if (status == Status.ALTERNATIVE && !failed.escalated()) {
            if (failed.attempts() >= failed.budget().maxRecoveryAttempts()) {
                next = escalate(failed);
            } else if (action.severity() == Impact.Severity.HIGH ||
                    (action.kind() != Kind.REPLAN && action.kind() != Kind.REVALIDATE)) {
                outcome = "REVIEW_REQUIRED";
                next = review(failed, key);
            } else {
                String method = switch (diagnosis.type()) {
                    case IMPLEMENTATION_ERROR -> "Developer rework against requirement and rerun tests";
                    case TEST_DEFECT -> "Tester verify assertion against requirement";
                    default -> throw new IllegalStateException("No alternative for " + diagnosis.type());
                };
                var replacement = new Action(key, action.kind(), action.subject(), action.prerequisites(),
                        action.severity(), action.inputVersion(), method);
                var revised = failed.actions().values().stream().map(a -> a.id().equals(key) ? replacement : a).toList();
                try {
                    // Existing model additions already belong to the DAG. Never propose them twice.
                    next = plan(id, failed.budget(), revised, false);
                    outcome = next.results().containsKey(key) ? "STRATEGY_REVIEW" : "REPLANNED";
                } catch (RepeatedStrategyException | SecurityException blocked) {
                    outcome = blocked instanceof SecurityException ? "POLICY_DENIED" : "REPEATED_STRATEGY";
                    next = review(failed, key);
                }
            }
        }
        var affected = new ReplanningEngine().affected(failed.actions(), Set.of(key));
        j.put(routeId, "CLASSIFIED_FAILURE_ROUTED", new FailureRoute(id, key, attempt, diagnosis, affected,
                failed.version(), next.version(), next.escalated() ? "ESCALATED" : outcome));
        return next;
    }

    private RecoveryPlan review(RecoveryPlan plan, UUID key) {
        var r = plan.results().get(key);
        return record(plan, key, new Receipt(r.attemptId(), Status.WAITING_FOR_HUMAN, r.failure(), r.evidence()));
    }

    public static Status strategy(FailureType failure, Impact.Severity risk) {
        if (risk == Impact.Severity.CRITICAL || failure == FailureType.UNKNOWN) return Status.WAITING_FOR_HUMAN;
        return switch (failure) {
            case INFRASTRUCTURE_ERROR -> risk == Impact.Severity.HIGH ? Status.MANUAL : Status.RETRY;
            case IMPLEMENTATION_ERROR, TEST_DEFECT -> Status.ALTERNATIVE;
            default -> Status.WAITING_FOR_HUMAN;
        };
    }

    public RecoveryPlan human(UUID id, UUID key, Status resolution, String reviewer, String evidence) {
        var p = j.require(id, RecoveryPlan.class);
        var old = p.results().get(key);
        if (old == null || !Set.of(Status.MANUAL, Status.WAITING_FOR_HUMAN, Status.ALTERNATIVE).contains(old.status())
                || !Set.of(Status.DONE, Status.RETRY, Status.ABORTED, Status.MANUAL).contains(resolution))
            throw new IllegalStateException("Invalid manual transition");
        j.put(UUID.randomUUID(), "RECOVERY_REVIEWED", new Hierarchy.Approval(reviewer, evidence, key, j.now()));
        var next = record(p, key, new Receipt(old.attemptId(), resolution, old.failure(), evidence));
        if (resolution == Status.DONE || resolution == Status.RETRY)
            memory.observe(p, key, new Receipt(old.attemptId(), resolution, null, evidence), List.of(evidence));
        attempts.record(next, key, null, evidence, List.of(evidence));
        return next;
    }

    private RecoveryPlan record(RecoveryPlan p, UUID key, Receipt r) {
        if (r.evidence().isBlank()) throw new IllegalArgumentException("Evidence required");
        var receipts = new HashMap<>(p.results());
        receipts.put(key, r);
        boolean exhausted = p.expired(j.now()) || r.status() == Status.ABORTED ||
                (r.status() == Status.RETRY && (p.attempts() >= p.budget().maxRecoveryAttempts()
                || (p.actions().get(key).kind() == Kind.COMPENSATE && p.compensations() >= p.budget().maxCompensationAttempts())));
        return save(p, receipts, p.attempts(), p.compensations(), exhausted || p.escalated(), "RECOVERY_ACTION_RECORDED");
    }
    private RecoveryPlan escalate(RecoveryPlan p) {
        if (p.escalated()) return p;
        attempts.close(p, AttemptOutcome.ESCALATED);
        return save(p, p.results(), p.attempts(), p.compensations(), true, "RECOVERY_ESCALATED");
    }
    private RecoveryPlan save(RecoveryPlan p, Map<UUID, Receipt> receipts, int attempts, int undo,
                              boolean escalated, String event) {
        var next = new RecoveryPlan(p.id(), p.version(), p.started(), p.budget(), p.tokens(), attempts, undo,
                p.actions(), receipts, escalated);
        j.put(p.id(), escalated ? "RECOVERY_ESCALATED" : event, next);
        return next;
    }
}
