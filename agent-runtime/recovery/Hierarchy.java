package recovery;

import decision.DependencyType;
import domain.AgentEvent;
import execution.*;
import java.time.*;
import java.util.*;
import static execution.ExecutionStatus.*;

/** Ownership and execution permissions. Child state is preserved during parent suspension. */
public final class Hierarchy {
    public enum Scope { PROJECT, WORKFLOW, TASK }
    public enum Status { ACTIVE, COMPLETED, CANCELLED }
    public enum Condition { WORKFLOW_COMPLETED, TASK_COMPLETED, ARTIFACT_AVAILABLE, DECISION_ACCEPTED, APPROVAL_GRANTED }
    public enum Strategy { KEEP_COMPLETED, REOPEN, CREATE_SUCCESSOR_WORKFLOW, REQUEST_HUMAN_REVIEW }
    public record Unit(UUID owner, Scope scope, String name, Status status, long fence, Set<UUID> holds, UUID predecessor) {
        public Unit { holds = Set.copyOf(holds); }
    }
    public record Dependency(UUID consumer, UUID producer, DependencyType type, Condition condition,
                             UUID required, boolean fulfilled, UUID negotiation) {
        boolean blocks() { return type == DependencyType.HARD && !fulfilled; }
    }
    public record Completion(boolean requiredTasks, boolean testsPassed, boolean decisionsValid,
                             boolean negotiationsResolved, boolean effectsResolved, boolean artifactsPublished,
                             boolean definitionOfDone) {
        public boolean eligible() {
            return requiredTasks && testsPassed && decisionsValid && negotiationsResolved
                    && effectsResolved && artifactsPublished && definitionOfDone;
        }
    }
    public record Approval(String reviewer, String evidence, UUID reason, Instant at) {
        public Approval {
            if (reviewer.isBlank() || evidence.isBlank()) throw new IllegalArgumentException("Review evidence required");
        }
    }
    private final Journal j;
    public Hierarchy(Journal j) { this.j = j; }

    public void create(UUID id, Scope scope, UUID parent, String name) {
        add(id, scope, parent, name, null);
    }

    private void add(UUID id, Scope scope, UUID parent, String name, UUID predecessor) {
        if (j.version(id) != 0 || name.isBlank()) throw new IllegalArgumentException("Duplicate or unnamed unit");
        if (scope == Scope.PROJECT) {
            if (parent != null || !id.equals(j.project())) throw new IllegalArgumentException("Invalid project");
        } else {
            var owner = j.require(parent, Unit.class);
            if (owner.status() != Status.ACTIVE || owner.scope() != (scope == Scope.TASK ? Scope.WORKFLOW : Scope.PROJECT))
                throw new IllegalArgumentException("Invalid owner");
        }
        j.put(id, scope == Scope.TASK ? "TASK_ATTACHED" : scope + "_CREATED",
                new Unit(parent, scope, name, Status.ACTIVE, 1, Set.of(), predecessor));
    }

    public void suspend(UUID id, UUID reason) { hold(id, reason, true); }

    void hold(UUID id, UUID reason, boolean add) {
        var unit = j.require(id, Unit.class);
        var holds = new HashSet<>(unit.holds());
        if (!(add ? holds.add(reason) : holds.remove(reason))) return;
        j.put(id, unit.scope() + (add ? "_SUSPENDED" : "_RELEASED"),
                new Unit(unit.owner(), unit.scope(), unit.name(), unit.status(), unit.fence()+1, holds, unit.predecessor()));
    }

    public void effectHold(UUID task, UUID id) {
        var effect = j.require(id, sideeffect.SideEffect.class);
        if (!j.require(effect.stepId(), sideeffect.SideEffectTracker.Step.class).task().equals(task))
            throw new IllegalArgumentException("Wrong effect owner");
        hold(task, id, switch (effect.status()) { case UNKNOWN, FAILED -> true; default -> false; });
    }

    public void approve(UUID id, UUID reason, String reviewer, String evidence) {
        if (!j.require(id, Unit.class).holds().contains(reason)) throw new IllegalArgumentException("Unknown hold");
        if (j.find(reason, ImpactGraph.Restriction.class).isPresent()) throw new IllegalStateException("Review artifact first");
        if (j.find(reason, sideeffect.SideEffect.class).isPresent()) throw new IllegalStateException("Verify effect first");
        if (j.find(reason, Impact.Assessment.class).isPresent()) throw new IllegalStateException("Use impact review");
        if (j.find(reason, Dependency.class).isPresent()) throw new IllegalStateException("Resolve dependency first");
        j.put(UUID.randomUUID(), "RESUME_APPROVED", new Approval(reviewer, evidence, reason, j.now()));
        hold(id, reason, false);
    }

    public Set<UUID> holds(UUID id) {
        var result = new HashSet<UUID>();
        for (var current = id; current != null;) {
            var unit = j.require(current, Unit.class);
            result.addAll(unit.holds());
            current = unit.owner();
        }
        return Set.copyOf(result);
    }

    public UUID dependency(UUID consumer, UUID producer, DependencyType type, Condition condition, UUID required) {
        var a = j.require(consumer, Unit.class);
        var b = j.require(producer, Unit.class);
        if (a.scope() != b.scope() || a.scope() == Scope.PROJECT || consumer.equals(producer))
            throw new IllegalArgumentException("Invalid dependency endpoints");
        UUID id = Journal.key(consumer + "/" + producer + "/" + condition + "/" + required);
        if (j.version(id) > 0) return id;
        var cyclic = type == DependencyType.HARD && reaches(producer, consumer);
        var edge = new Dependency(consumer, producer, type, condition, required, false, cyclic ? UUID.randomUUID() : null);
        j.put(id, cyclic ? "CYCLE_NEGOTIATION_REQUESTED" : "DEPENDENCY_ADDED", edge);
        if (edge.blocks()) hold(consumer, id, true);
        return id;
    }

    private boolean reaches(UUID producer, UUID consumer) {
        var edges = j.all(Dependency.class).filter(Dependency::blocks).toList();
        var seen = new HashSet<UUID>();
        var pending = new ArrayDeque<UUID>();
        pending.add(producer);
        while (!pending.isEmpty()) {
            var id = pending.remove();
            if (id.equals(consumer)) return true;
            if (seen.add(id)) edges.stream().filter(e -> e.consumer().equals(id)).map(Dependency::producer).forEach(pending::add);
        }
        return false;
    }

    public void satisfy(UUID id, Condition condition, UUID evidence) {
        var d = j.require(id, Dependency.class);
        if (d.negotiation() != null || d.condition() != condition || !Objects.equals(d.required(), evidence))
            throw new IllegalArgumentException("Condition mismatch or cycle awaiting negotiation");
        if (condition == Condition.WORKFLOW_COMPLETED && j.require(d.producer(), Unit.class).status() != Status.COMPLETED)
            throw new IllegalStateException("Workflow incomplete");
        if (d.fulfilled()) return;
        j.put(id, "DEPENDENCY_SATISFIED", new Dependency(d.consumer(), d.producer(), d.type(), condition, evidence, true, null));
        hold(d.consumer(), id, false);
    }

    public void relaxCycle(UUID id, UUID votingTask, negotiation.NegotiationEngine engine) {
        var d = j.require(id, Dependency.class);
        var owner = j.require(votingTask, Unit.class);
        if (d.negotiation() == null || owner.scope() != Scope.TASK
                || (!d.consumer().equals(votingTask) && !d.consumer().equals(owner.owner())))
            throw new IllegalStateException("Expected a vote in the affected scope");
        var vote = engine.session(votingTask.toString(), d.negotiation());
        if (!vote.canReuseDecision() || !vote.messages().stream().filter(m -> m.round() == vote.round())
                .findFirst().orElseThrow().evidenceReferences().contains(id + "/RELAX"))
            throw new IllegalStateException("Accepted cycle negotiation required");
        j.put(id, "CYCLE_RESOLVED", new Dependency(d.consumer(), d.producer(), DependencyType.SOFT,
                d.condition(), d.required(), false, null));
        hold(d.consumer(), id, false);
    }

    public void complete(UUID workflow, Completion checks) {
        var u = j.require(workflow, Unit.class);
        if (u.scope() != Scope.WORKFLOW || u.status() != Status.ACTIVE || !holds(workflow).isEmpty()
                || !checks.eligible() || j.all(Unit.class).anyMatch(child -> workflow.equals(child.owner()) && !child.holds().isEmpty()))
            throw new IllegalStateException("Completion conditions not met");
        j.put(UUID.randomUUID(), "COMPLETION_VERIFIED", checks);
        j.put(workflow, "WORKFLOW_COMPLETED", new Unit(u.owner(), u.scope(), u.name(), Status.COMPLETED,
                u.fence()+1, u.holds(), u.predecessor()));
    }

    public UUID change(UUID workflow, Strategy strategy) {
        var u = j.require(workflow, Unit.class);
        if (u.scope() != Scope.WORKFLOW || u.status() != Status.COMPLETED) throw new IllegalStateException("Expected completed workflow");
        if (strategy == Strategy.CREATE_SUCCESSOR_WORKFLOW) {
            UUID next = UUID.randomUUID();
            add(next, Scope.WORKFLOW, u.owner(), u.name(), workflow);
            return next;
        }
        if (strategy == Strategy.REOPEN) j.put(workflow, "WORKFLOW_REOPENED",
                new Unit(u.owner(), u.scope(), u.name(), Status.ACTIVE, u.fence()+1, u.holds(), u.predecessor()));
        if (strategy == Strategy.REQUEST_HUMAN_REVIEW) suspend(workflow, UUID.randomUUID());
        return workflow;
    }

    private Unit active(UUID id) {
        var unit = j.require(id, Unit.class);
        if (unit.status() != Status.ACTIVE || !unit.holds().isEmpty()) throw new IllegalStateException("Execution blocked by " + id);
        return unit;
    }

    public static GuardContext guard(RecoveryStore store, UUID task) {
        var owner = store.projectOf(task);
        if (owner.isEmpty()) return null;
        var hierarchy = new Hierarchy(new Journal(store, owner.get(), Clock.systemUTC(), task));
        var t = hierarchy.active(task);
        var w = hierarchy.active(t.owner());
        var p = hierarchy.active(w.owner());
        return new GuardContext(w.owner(), t.owner(), p.fence(), w.fence(), t.fence());
    }

    public static ExecutionReservation guardTransition(RecoveryStore store, ExecutionReservation old,
                                                       ExecutionReservation next, AgentEvent result) {
        if (next.status() == RESERVED && (old == null || !next.reservationId().equals(old.reservationId())))
            return next.withGuard(guard(store, next.taskId()));
        if (result != null || (next.status() == RUNNING && (old == null || old.cancellationStatus() == next.cancellationStatus()))) {
            if (!Objects.equals(next.guard(), guard(store, next.taskId()))) throw new IllegalStateException("Execution fence changed");
        }
        return next;
    }
}
