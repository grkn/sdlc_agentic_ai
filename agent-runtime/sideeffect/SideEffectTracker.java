package sideeffect;

import execution.ExecutionCharacteristics;
import recovery.*;
import java.util.*;
import static sideeffect.SideEffect.*;
import static sideeffect.SideEffect.Status.*;

/** A graph inference opens a verification request. Only direct evidence can confirm an effect. */
public final class SideEffectTracker {
    public enum StepStatus { PENDING, RUNNING, COMPLETED, FAILED, CANCELLED, UNKNOWN }
    public record Step(UUID task, UUID execution, int sequence, String name, StepStatus status,
                       ExecutionCharacteristics characteristics) {}
    private final Journal j;
    public SideEffectTracker(Journal journal) { j = journal; }

    public UUID step(UUID task, UUID execution, int sequence, String name, ExecutionCharacteristics characteristics) {
        if (sequence < 1 || j.require(task, Hierarchy.Unit.class).scope() != Hierarchy.Scope.TASK)
            throw new IllegalArgumentException("Invalid step owner or sequence");
        UUID id = Journal.key(execution + "/step/" + sequence);
        if (j.version(id) != 0) throw new IllegalStateException("Step exists");
        j.put(id, "STEP_REGISTERED", new Step(task, execution, sequence, name, StepStatus.PENDING, characteristics));
        return id;
    }

    public void move(UUID id, StepStatus next) {
        var s = j.require(id, Step.class);
        if (next == s.status()) return;
        if (s.status() == StepStatus.PENDING && next == StepStatus.RUNNING) {
            if (!new Hierarchy(j).holds(s.task()).isEmpty()) throw new IllegalStateException("Suspended step");
        } else if (!(s.status() == StepStatus.PENDING && next == StepStatus.CANCELLED)
                && !((s.status() == StepStatus.RUNNING || s.status() == StepStatus.UNKNOWN)
                && next != StepStatus.PENDING && next != StepStatus.RUNNING)) throw new IllegalStateException("Invalid step transition");
        if (s.status() == StepStatus.RUNNING && next == StepStatus.CANCELLED && !s.characteristics().supportsCancellation())
            throw new IllegalStateException("Unsafe cancellation");
        j.put(id, "STEP_" + next, new Step(s.task(), s.execution(), s.sequence(), s.name(), next, s.characteristics()));
    }

    public UUID register(UUID stepId, String key, Type type, String resource, Set<UUID> parents, Evidence proof) {
        var step = j.require(stepId, Step.class);
        var id = Journal.key(step.execution() + "/effect/" + key);
        for (var parent : parents) j.require(parent, SideEffect.class);
        var initial = proof.source() == Source.AGENT_DECLARED ? INTENDED : UNKNOWN;
        var value = new SideEffect(step.execution(), stepId, type, resource, step.characteristics().reversibility(),
                key, initial, parents, List.of(proof), Undo.NONE);
        if (j.version(id) > 0) {
            var old = j.require(id, SideEffect.class);
            if (!old.stepId().equals(stepId) || old.type() != type || !old.resourceId().equals(resource)
                    || !old.prerequisites().equals(parents)) throw new IllegalStateException("Conflicting effect key");
            return id;
        }
        j.put(id, initial == INTENDED ? "SIDE_EFFECT_INTENDED" : "SIDE_EFFECT_DISCOVERED", value);
        if (initial == UNKNOWN) new Hierarchy(j).suspend(step.task(), id);
        return id;
    }

    public void observe(UUID id, Status next, Evidence proof) {
        var e = j.require(id, SideEffect.class);
        if (e.status() == next && e.evidence().contains(proof)) return;
        var step = j.require(e.stepId(), Step.class);
        var permitted = switch (e.status()) {
            case INTENDED -> next == IN_PROGRESS || next == NOT_APPLIED;
            case IN_PROGRESS -> next == APPLIED || next == FAILED || next == UNKNOWN || next == NOT_APPLIED;
            case FAILED, UNKNOWN -> next == APPLIED || next == NOT_APPLIED || next == UNKNOWN;
            default -> false;
        };
        if (!permitted || proof.source() == Source.GRAPH_DERIVED || proof.source() == Source.AGENT_DECLARED)
            throw new IllegalStateException("Invalid transition or missing proof");
        if (next == IN_PROGRESS && (step.status() != StepStatus.RUNNING || !new Hierarchy(j).holds(step.task()).isEmpty()
                || e.prerequisites().stream().anyMatch(p -> j.require(p, SideEffect.class).status() != APPLIED)))
            throw new IllegalStateException("Step not ready");
        if ((e.status() == UNKNOWN || e.status() == FAILED) && proof.source() != Source.EXTERNAL_VERIFICATION
                && proof.source() != Source.HUMAN) throw new IllegalStateException("Reconciliation required");
        var evidence = new ArrayList<>(e.evidence());
        evidence.add(proof);
        j.put(id, "SIDE_EFFECT_" + next, copy(e, next, e.compensation(), evidence));
        new Hierarchy(j).effectHold(step.task(), id);
    }

    public void compensate(UUID id, Undo next, Evidence proof) {
        var e = j.require(id, SideEffect.class);
        var step = j.require(e.stepId(), Step.class);
        if (e.status() != APPLIED || !step.characteristics().supportsCompensation()
                || e.reversibility() == ExecutionCharacteristics.Reversibility.IRREVERSIBLE
                || e.reversibility() == ExecutionCharacteristics.Reversibility.UNKNOWN)
            throw new IllegalStateException("Effect cannot be compensated");
        boolean allowed = switch (e.compensation()) {
            case NONE -> next == Undo.REQUIRED;
            case REQUIRED, FAILED -> next == Undo.RUNNING;
            case RUNNING -> next == Undo.SUCCEEDED || next == Undo.FAILED;
            default -> false;
        };
        if (!allowed || (next == Undo.RUNNING && j.all(SideEffect.class).anyMatch(child ->
                child.prerequisites().contains(id) && child.status() != NOT_APPLIED && child.compensation() != Undo.SUCCEEDED)))
            throw new IllegalStateException("Invalid compensation order");
        if (proof.source() == Source.GRAPH_DERIVED || proof.source() == Source.AGENT_DECLARED)
            throw new IllegalStateException("Compensation evidence required");
        var evidence = new ArrayList<>(e.evidence());
        evidence.add(proof);
        j.put(id, "EFFECT_COMPENSATION_" + next, copy(e, APPLIED, next, evidence));
    }

    private SideEffect copy(SideEffect e, Status status, Undo undo, List<Evidence> evidence) {
        return new SideEffect(e.executionId(), e.stepId(), e.type(), e.resourceId(), e.reversibility(),
                e.idempotencyKey(), status, e.prerequisites(), evidence, undo);
    }
}
