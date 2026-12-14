package recovery;

import classifier.FailureType;
import classifier.FailureContext;
import classifier.EvidenceFailureClassifier;
import decision.*;
import domain.*;
import execution.*;
import negotiation.NegotiationEngine;
import recovery.planning.*;
import recovery.planning.RecoveryPlan.*;
import sideeffect.*;
import state.*;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import recovery.Impact.Severity;

/** A short-lived journal per command. External handlers run only after a successful claim commit. */
public final class RecoveryCoordinator {
    public record Incident(UUID task, String resource, UUID change, ImpactGraph.Report report, UUID plan) {}
    public record Result(FailureType failure, String evidence, List<String> references, FailureContext context) {
        public Result(FailureType failure, String evidence, List<String> references) {
            this(failure, evidence, references, null);
        }
        public static Result failed(FailureContext context, List<String> references) {
            String evidence = String.join("\n", context.evidence());
            return new Result(null, evidence.isBlank() ? "No diagnostic evidence" : evidence, references, context);
        }
        public Result(FailureType failure, String evidence) { this(failure, evidence, List.of(evidence)); }
        public Result {
            if (context != null && failure != null) throw new IllegalArgumentException("Conflicting diagnoses");
            references = List.copyOf(references);
            if (evidence.isBlank()) throw new IllegalArgumentException("Missing receipt");
        }
    }
    public record Advice(Severity estimate, int business, int sensitivity, int cost,
                         boolean criticalLoss, List<String> evidence) {
        public static Advice defaults() { return new Advice(Severity.NONE, 0, 0, 0, false, List.of()); }
    }
    private final EventStore store;
    private final RecoveryStore ledger;
    private final UUID project;
    private final Clock clock;
    private final Duration window;
    private final Impact.Policy scoring;
    private final RecoveryPlanner.Policy permissions;
    private final RecoveryPlanner.Model model;
    private final ExecutionCoordinator executions;
    private final NegotiationEngine negotiations;

    public RecoveryCoordinator(EventStore store, UUID project, ExecutionCoordinator executions, NegotiationEngine negotiations) {
        this(store, project, executions, negotiations, Clock.systemUTC(), Duration.ofMinutes(5),
                new Impact.DefaultPolicy(), a -> a.kind() != Kind.RESUME && a.kind() != Kind.REEXECUTE, (actions, tokens) -> RecoveryPlanner.Proposal.none());
    }

    public RecoveryCoordinator(EventStore store, UUID project, ExecutionCoordinator executions, NegotiationEngine negotiations,
                               Clock clock, Duration window, Impact.Policy scoring, RecoveryPlanner.Policy permissions,
                               RecoveryPlanner.Model model) {
        this.store = store;
        ledger = (RecoveryStore) store;
        this.project = project;
        this.clock = clock;
        this.window = window;
        this.scoring = scoring;
        this.permissions = permissions;
        this.model = model;
        this.executions = executions;
        this.negotiations = negotiations;
    }

    public planner.HybridPlanner hybrid() { return new planner.HybridPlanner(this, new StateManager(store)); }

    public Journal read() { return new Journal(ledger, project, clock, UUID.randomUUID()); }
    public <T> T write(UUID cause, Function<Journal,T> command) {
        var j = new Journal(ledger, project, clock, cause);
        var value = command.apply(j);
        j.commit();
        return value;
    }
    public RecoveryPlanner planner(Journal j) { return new RecoveryPlanner(j, permissions, model); }
    public Impact impact(Journal j) { return new Impact(j, scoring, window); }
    public ImpactGraph graph(Journal j) { return new ImpactGraph(j, store); }
    public ScopedDecisions decisions(Journal j) { return new ScopedDecisions(j, negotiations); }

    public void attach(UUID workflow, String task) {
        var id = TaskIds.from(task);
        if (store.getEvents(id).isEmpty()) throw new IllegalArgumentException("Unknown task");
        write(id, j -> {
            new Hierarchy(j).create(id, Hierarchy.Scope.TASK, workflow, task);
            return id;
        });
    }

    public void complete(UUID workflow, Hierarchy.Completion evidence) {
        write(workflow, j -> {
            for (var id : j.ids(Hierarchy.Unit.class)) {
                if (workflow.equals(j.require(id, Hierarchy.Unit.class).owner())
                        && new StateManager(store).load(id).agentState().status() != TaskStatus.COMPLETED)
                    throw new IllegalStateException("Incomplete task " + id);
            }
            new Hierarchy(j).complete(workflow, evidence);
            return workflow;
        });
    }

    public Incident assess(UUID task, String resource, UUID change, Advice advice, RecoveryBudget budget) {
        if (!ledger.projectOf(task).filter(project::equals).isPresent()) throw new IllegalArgumentException("Unknown project task");
        var incidentId = Journal.key(task + "/incident/" + resource);
        return write(change, j -> {
            var previous = j.find(incidentId, Incident.class).orElse(null);
            if (previous != null && !previous.change().equals(change)
                    && j.require(previous.plan(), RecoveryPlan.class).complete()) previous = null;
            var report = graph(j).analyze(task, resource, change);
            var impact = impact(j);
            if (previous != null && !previous.report().scope().equals(report.scope()))
                impact.resolve(previous.report().scope(), incidentId);
            var receipts = new HashMap<UUID, ExecutionReservation>();
            for (var execution : report.executions())
                ((ExecutionReservationStore) store).reservation(execution).ifPresent(r -> receipts.put(execution, r));
            var effects = report.effects().stream().map(id -> j.require(id, SideEffect.class)).toList();
            var types = EnumSet.noneOf(SideEffect.Type.class);
            effects.stream().filter(e -> e.compensation() != SideEffect.Undo.SUCCEEDED && e.status() != SideEffect.Status.NOT_APPLIED)
                    .forEach(e -> types.add(e.type()));
            var reversal = receipts.values().stream().map(r -> r.characteristics().reversibility())
                    .max(Comparator.naturalOrder()).orElse(ExecutionCharacteristics.Reversibility.REVERSIBLE);
            for (var e : effects) if (e.reversibility().compareTo(reversal) > 0) reversal = e.reversibility();
            boolean unknown = effects.stream().anyMatch(e -> e.status() == SideEffect.Status.UNKNOWN
                    || e.status() == SideEffect.Status.FAILED)
                    || receipts.values().stream().anyMatch(r -> r.status() == ExecutionStatus.UNKNOWN
                    || r.status() == ExecutionStatus.RECONCILIATION_REQUIRED);
            var status = unknown ? ExecutionStatus.UNKNOWN : receipts.values().stream()
                    .map(ExecutionReservation::status).max(Comparator.comparingInt(s -> switch (s) {
                        case RELEASED, EXPIRED, ABORTED -> 0; case RESERVED -> 1; default -> 2;
                    })).orElse(ExecutionStatus.RESERVED);
            var dependency = receipts.values().stream().flatMap(r -> r.dependencies().stream())
                    .filter(d -> d.dependencyId().equals(resource)).map(DecisionDependency::dependencyType)
                    .min(Comparator.naturalOrder()).orElse(DependencyType.HARD);
            var factors = new Impact.Factors(dependency, status, reversal, types,
                    report.executions().size(), report.reviews().size(), advice.business(), advice.sensitivity(), advice.cost());
            var input = new Impact.Input(incidentId, factors, advice.estimate(), advice.evidence(), advice.criticalLoss(),
                    unknown, effects.stream().anyMatch(e -> e.compensation() == SideEffect.Undo.FAILED), report.tasks());
            var assessment = impact.assess(report.scope(), input);
            var actions = actions(j, task, report, receipts, assessment.effective(), change);
            UUID planId = previous == null ? Journal.key("plan/" + incidentId + "/" + change) : previous.plan();
            var plan = j.find(planId, RecoveryPlan.class);
            if (plan.isPresent()) {
                actions = actions.stream().map(a -> {
                    var old = plan.get().actions().get(a.id());
                    if (old == null || old.kind() != a.kind() || !old.inputVersion().equals(a.inputVersion())) return a;
                    return new RecoveryPlan.Action(a.id(), a.kind(), a.subject(), a.prerequisites(),
                            a.severity(), a.inputVersion(), old.strategy());
                }).toList();
            }
            if (plan.isEmpty() || previous == null || !new HashSet<>(plan.get().actions().values()).containsAll(actions)
                    || !previous.report().equals(report)) planner(j).plan(planId, budget, actions);
            var incident = new Incident(task, resource, change, report, planId);
            if (!incident.equals(previous)) j.put(incidentId, "IMPACT_DETECTED", incident);
            return incident;
        });
    }

    private List<RecoveryPlan.Action> actions(Journal j, UUID task, ImpactGraph.Report report, Map<UUID,ExecutionReservation> receipts,
                                              Severity severity, UUID change) {
        var list = new ArrayList<RecoveryPlan.Action>();
        var beforeDecision = new HashSet<UUID>();
        for (var id : report.executions()) {
            var r = receipts.get(id);
            var kind = r == null ? Kind.CANCEL : switch (r.status()) {
                case RESERVED, RELEASED, EXPIRED -> Kind.CANCEL;
                case RUNNING -> r.safelyCancellable() ? Kind.CANCEL : Kind.RECONCILE;
                case UNKNOWN, RECONCILIATION_REQUIRED -> Kind.RECONCILE;
                default -> Kind.REVALIDATE;
            };
            var revision = r == null ? "pending" : r.reservationId()+"/"+r.status();
            if (kind == Kind.REVALIDATE) revision += "/" + change;
            var step = action(kind, id, Set.of(), severity, revision);
            list.add(step);
            beforeDecision.add(step.id());
        }
        for (var id : report.effects()) {
            var e = j.require(id, SideEffect.class);
            if (e.compensation() == SideEffect.Undo.SUCCEEDED || e.status() == SideEffect.Status.NOT_APPLIED) continue;
            var characteristics = j.require(e.stepId(), SideEffectTracker.Step.class).characteristics();
            var kind = switch (e.status()) {
                case INTENDED -> Kind.CANCEL;
                case IN_PROGRESS -> characteristics.supportsCancellation() ? Kind.CANCEL : Kind.RECONCILE;
                case APPLIED -> characteristics.supportsCompensation() && switch (e.reversibility()) {
                    case REVERSIBLE, PARTIALLY_REVERSIBLE -> true; default -> false;
                } ? Kind.COMPENSATE : Kind.HUMAN_REVIEW;
                case UNKNOWN, FAILED -> Kind.RECONCILE;
                default -> throw new IllegalStateException();
            };
            var parents = new HashSet<UUID>();
            for (var child : report.effects()) {
                var dependent = j.require(child, SideEffect.class);
                if (dependent.prerequisites().contains(id) && dependent.status() != SideEffect.Status.NOT_APPLIED
                        && dependent.compensation() != SideEffect.Undo.SUCCEEDED) parents.add(actionId(child));
            }
            var step = action(kind, id, parents, severity, Long.toString(j.version(id)));
            list.add(step);
            beforeDecision.add(step.id());
        }
        for (var review : report.reviews())
            list.add(action(Kind.RENEGOTIATE, review, Set.of(), severity, change + "/" + j.version(review)));
        var graph = negotiations.graph(task.toString());
        for (var decision : report.decisions()) {
            var parents = new HashSet<UUID>(beforeDecision);
            var node = graph.nodes().get(decision);
            if (node != null) for (var parent : node.parents()) if (report.decisions().contains(parent)) parents.add(actionId(parent));
            list.add(action(Kind.RENEGOTIATE, decision, parents, severity, change.toString()));
        }
        var leaves = new HashSet<UUID>();
        list.forEach(a -> leaves.add(a.id()));
        list.add(action(Kind.REPLAN, report.scope(), leaves, severity, change.toString()));
        return list;
    }

    private UUID actionId(UUID subject) { return Journal.key("action/" + subject); }
    private RecoveryPlan.Action action(Kind kind, UUID subject, Set<UUID> parents, Severity severity, String version) {
        return new RecoveryPlan.Action(actionId(subject), kind, subject, parents, severity, version);
    }

    public RecoveryPlan dispatch(UUID planId, UUID key, Function<RecoveryPlan.Action, Result> handler) {
        return dispatch(read().require(planId, RecoveryPlan.class), key, handler);
    }

    public RecoveryPlan dispatch(RecoveryPlan expected, UUID key, Function<RecoveryPlan.Action, Result> handler) {
        var planId = expected.id();
        var plan = write(planId, j -> {
            if (!j.require(planId, RecoveryPlan.class).equals(expected))
                throw new IllegalStateException("Stale local action selection");
            return planner(j).claim(planId, Set.of(key));
        });
        var claim = plan.results().get(key);
        if (plan.escalated() || claim.status() != Status.RUNNING) return plan;
        return record(planId, key, claim.attemptId(), invoke(plan.actions().get(key), handler));
    }

    public RecoveryPlan parallel(UUID planId, Set<UUID> keys, Executor executor,
                                 Function<RecoveryPlan.Action, Result> handler) {
        var batch = Set.copyOf(keys);
        var plan = write(planId, j -> planner(j).claim(planId, batch));
        if (plan.escalated()) return plan;
        var running = new LinkedHashMap<UUID, CompletableFuture<Result>>();
        for (var key : batch) {
            if (plan.results().get(key).status() != Status.RUNNING) continue;
            var action = plan.actions().get(key);
            try {
                running.put(key, CompletableFuture.supplyAsync(() -> invoke(action, handler), executor));
            } catch (java.util.concurrent.RejectedExecutionException ex) {
                running.put(key, CompletableFuture.completedFuture(new Result(FailureType.INFRASTRUCTURE_ERROR, "Executor rejected work")));
            }
        }
        for (var entry : running.entrySet()) {
            var key = entry.getKey();
            plan = record(planId, key, plan.results().get(key).attemptId(), entry.getValue().join());
        }
        return plan;
    }

    private Result invoke(RecoveryPlan.Action action, Function<RecoveryPlan.Action, Result> handler) {
        try { return Objects.requireNonNull(handler.apply(action)); }
        catch (RuntimeException ex) { return new Result(FailureType.UNKNOWN, ex.getClass().getName()); }
    }

    /** Retry receipt persistence only. Never repeat a destination call after a journal conflict. */
    public RecoveryPlan record(UUID plan, UUID key, UUID attempt, Result result) {
        var diagnosis = result.context() == null ? null : new EvidenceFailureClassifier().classify(result.context());
        for (int retry = 0; ; retry++) {
            try {
                return write(attempt, j -> diagnosis == null
                        ? planner(j).finish(plan, key, attempt, result.failure(), result.evidence(), result.references())
                        : planner(j).finishClassified(plan, key, attempt, diagnosis, result.evidence(), result.references()));
            } catch (ConcurrencyConflictException conflict) {
                if (retry >= 4) throw conflict;
            }
        }
    }

    public Result handleExecution(RecoveryPlan.Action action, SafeCancellation cancel, ReconciliationService lookup) {
        var id = action.subject();
        var receipt = ((ExecutionReservationStore) store).reservation(id);
        if (receipt.isEmpty()) {
            if (action.kind() != Kind.CANCEL) throw new IllegalArgumentException("Missing execution");
            var j = read();
            for (var task : j.ids(Hierarchy.Unit.class)) {
                if (j.require(task, Hierarchy.Unit.class).scope() != Hierarchy.Scope.TASK) continue;
                var state = new StateManager(store).load(task);
                if (state.lastEvent().eventId().equals(id)) {
                    executions.cancelUnreserved(state);
                    break;
                }
            }
            receipt = ((ExecutionReservationStore) store).reservation(id);
            if (receipt.isEmpty()) throw new IllegalStateException("Pending action changed");
        }
        if (!ledger.projectOf(receipt.get().taskId()).filter(project::equals).isPresent())
            throw new IllegalArgumentException("Execution outside project");
        var outcome = switch (action.kind()) {
            case CANCEL, RECONCILE -> executions.stop(id, cancel, lookup);
            case REVALIDATE -> executions.revalidate(id);
            default -> throw new IllegalArgumentException("Not an execution action");
        };
        return switch (outcome) {
            case CANCELLED, VALID, COMPENSATED, INVALID -> new Result(null, outcome.name());
            case AWAIT_COMPLETION -> new Result(FailureType.INFRASTRUCTURE_ERROR, outcome.name());
            case RECONCILE, REVIEW_EFFECT -> new Result(FailureType.UNKNOWN, outcome.name());
        };
    }

    /** Replay unseen external resource edits. A host can call this on every scheduler tick. */
    public List<Incident> scan(UUID task, Advice advice, RecoveryBudget budget) {
        write(task, journal -> {
            for (var a : journal.all(Impact.Assessment.class).toList()) {
                if (a.stableSince() != null) impact(journal).refresh(a.target());
            }
            return task;
        });
        var history = store.getEvents(task);
        var edits = new HashSet<UUID>();
        for (var event : history) {
            if (event.type() == EventType.CONTEXT_UPDATED || event.type() == EventType.ARTIFACT_STORED)
                edits.add(event.eventId());
        }
        var latest = new LinkedHashMap<String, UUID>();
        for (var change : new StateManager(store).resourceChanges(task.toString())) {
            if (edits.contains(change.eventId()) && change.previousVersion() > 0)
                latest.put(change.resourceId(), change.eventId());
        }
        var results = new ArrayList<Incident>();
        for (var entry : latest.entrySet()) {
            var j = read();
            var previous = j.find(Journal.key(task + "/incident/" + entry.getKey()), Incident.class);
            if (previous.isPresent() && previous.get().change().equals(entry.getValue())) {
                var plan = j.require(previous.get().plan(), RecoveryPlan.class);
                if (!plan.complete() && !plan.escalated() && plan.results().values().stream().noneMatch(r -> r.status() == Status.RUNNING)) {
                    var revised = assess(task, entry.getKey(), entry.getValue(), advice, budget);
                    if (!revised.equals(previous.get()) || read().require(revised.plan(), RecoveryPlan.class).version() != plan.version())
                        results.add(revised);
                }
                continue;
            }
            var report = graph(j).analyze(task, entry.getKey(), entry.getValue());
            if (report.decisions().isEmpty() && report.executions().isEmpty()) continue;
            results.add(assess(task, entry.getKey(), entry.getValue(), advice, budget));
        }
        return List.copyOf(results);
    }

    public void resolve(Incident incident) {
        write(incident.change(), j -> {
            var key = Journal.key(incident.task() + "/incident/" + incident.resource());
            if (!incident.equals(j.require(key, Incident.class)) || !j.require(incident.plan(), RecoveryPlan.class).complete())
                throw new IllegalStateException("Only a completed current plan can clear an incident");
            return impact(j).resolve(incident.report().scope(), key);
        });
    }

    public void resumeCancelled(UUID task, UUID planId) {
        var journal = read();
        if (!journal.require(planId, RecoveryPlan.class).complete()) throw new IllegalStateException("Incomplete recovery");
        var state = new StateManager(store).load(task);
        var pending = state.lastEvent();
        var receipt = executions.reservation(pending.eventId());
        if (!pending.type().startsAction() || receipt.status() != ExecutionStatus.ABORTED
                || !journal.all(Incident.class).anyMatch(i -> i.plan().equals(planId)
                && i.report().executions().contains(pending.eventId()))) throw new IllegalStateException("Not a recovered execution");
        new ExecutionGuard(store).check(state, receipt.action());
        var event = AgentEvent.create(state.agentState(), pending.type(), Map.of("recoveryOf", pending.eventId(),
                "action", receipt.action(), "targetStatus", receipt.action().target(), "agentName", receipt.ownerAgentId()));
        store.append(event, state.agentState().version());
    }
}
