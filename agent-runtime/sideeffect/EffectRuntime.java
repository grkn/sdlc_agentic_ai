package sideeffect;

import recovery.RecoveryCoordinator;
import state.ConcurrencyConflictException;
import java.util.UUID;
import java.util.function.Function;
import static sideeffect.SideEffect.*;

/** The caller registers and commits INTENDED first. Never retry external I/O on a journal conflict. */
public final class EffectRuntime {
    public record Observation(Status status, String reference) {
        public Observation {
            if (status == null || status == Status.INTENDED || status == Status.IN_PROGRESS || reference.isBlank())
                throw new IllegalArgumentException("Invalid effect observation");
        }
    }

    private final RecoveryCoordinator recovery;
    public EffectRuntime(RecoveryCoordinator recovery) { this.recovery = recovery; }

    public SideEffect dispatch(UUID id, Function<SideEffect, Observation> tool) {
        var effect = recovery.write(id, j -> {
            var current = j.require(id, SideEffect.class);
            if (current.status() != Status.INTENDED) throw new IllegalStateException("Effect already dispatched");
            new SideEffectTracker(j).observe(id, Status.IN_PROGRESS, receipt("dispatch"));
            return j.require(id, SideEffect.class);
        });
        Observation result;
        try { result = java.util.Objects.requireNonNull(tool.apply(effect)); }
        catch (RuntimeException failure) { result = new Observation(Status.UNKNOWN, failure.getClass().getName()); }
        return record(id, result.status(), receipt(result.reference()));
    }

    public SideEffect verify(UUID id, Function<SideEffect, Observation> lookup) {
        var current = recovery.read().require(id, SideEffect.class);
        if (current.status() != Status.UNKNOWN && current.status() != Status.FAILED && current.status() != Status.IN_PROGRESS)
            throw new IllegalStateException("Verification requires an uncertain effect");
        Observation proof;
        try { proof = java.util.Objects.requireNonNull(lookup.apply(current)); }
        catch (RuntimeException failure) { proof = new Observation(Status.UNKNOWN, failure.getClass().getName()); }
        return record(id, proof.status() == Status.FAILED ? Status.UNKNOWN : proof.status(),
                new Evidence(Source.EXTERNAL_VERIFICATION, proof.reference(), "destination"));
    }

    /** Run inside an approved COMPENSATE recovery action. The destination deduplicates by effect ID. */
    public SideEffect compensate(UUID id, Function<SideEffect, String> handler) {
        var claimed = recovery.write(id, j -> {
            var current = j.require(id, SideEffect.class);
            var tracker = new SideEffectTracker(j);
            if (current.compensation() == Undo.NONE) tracker.compensate(id, Undo.REQUIRED, receipt("requested"));
            tracker.compensate(id, Undo.RUNNING, receipt("undo/" + id));
            return j.require(id, SideEffect.class);
        });
        String confirmation;
        try {
            confirmation = handler.apply(claimed);
            if (confirmation == null || confirmation.isBlank()) throw new IllegalStateException("Missing undo receipt");
        } catch (RuntimeException ex) {
            finishUndo(id, Undo.FAILED, ex.getClass().getName());
            throw ex;
        }
        return finishUndo(id, Undo.SUCCEEDED, confirmation);
    }

    private SideEffect finishUndo(UUID id, Undo status, String reference) {
        for (int retry = 0; ; retry++) {
            try {
                return recovery.write(id, j -> {
                    new SideEffectTracker(j).compensate(id, status, receipt(reference));
                    return j.require(id, SideEffect.class);
                });
            } catch (ConcurrencyConflictException conflict) {
                if (retry >= 4) throw conflict;
            }
        }
    }

    private SideEffect record(UUID id, Status status, Evidence evidence) {
        for (int retry = 0; ; retry++) {
            try {
                return recovery.write(id, j -> {
                    new SideEffectTracker(j).observe(id, status, evidence);
                    return j.require(id, SideEffect.class);
                });
            } catch (ConcurrencyConflictException conflict) {
                if (retry >= 4) throw conflict;
            }
        }
    }

    private Evidence receipt(String value) { return new Evidence(Source.RUNTIME_OBSERVED, value, "runtime"); }
}
