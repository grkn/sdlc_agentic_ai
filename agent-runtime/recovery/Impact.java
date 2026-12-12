package recovery;

import decision.DependencyType;
import execution.ExecutionStatus;
import execution.ExecutionCharacteristics.Reversibility;
import sideeffect.SideEffect.Type;
import java.time.*;
import java.util.*;
import static recovery.Impact.Severity.*;
import static recovery.Hierarchy.Scope.*;

public final class Impact {
    public enum Severity { NONE, LOW, MEDIUM, HIGH, CRITICAL }
    public record Factors(DependencyType dependency, ExecutionStatus status, Reversibility reversibility,
                          Set<Type> effects, int executions, int artifacts, int business, int sensitivity, int cost) {
        public Factors {
            effects = Set.copyOf(effects);
            if (executions < 0 || artifacts < 0 || business < 0 || business > 100 || sensitivity < 0
                    || sensitivity > 100 || cost < 0 || cost > 100) throw new IllegalArgumentException("Invalid impact factors");
        }
    }
    public record Input(UUID rootCause, Factors factors, Severity agentEstimate, List<String> evidence,
                        boolean criticalLoss, boolean unresolvedEffect, boolean compensationFailed, Set<UUID> tasks) {
        public Input(UUID rootCause, Factors factors, Severity agentEstimate, List<String> evidence,
                     boolean criticalLoss, boolean unresolvedEffect, boolean compensationFailed) {
            this(rootCause, factors, agentEstimate, evidence, criticalLoss, unresolvedEffect, compensationFailed, Set.of());
        }
        public Input { tasks = Set.copyOf(tasks); evidence = List.copyOf(evidence); Objects.requireNonNull(rootCause); }
    }
    public record Assessment(UUID target, Map<UUID, Input> causes, int score, Severity calculated, Severity effective,
                             Instant stableSince, boolean approvalRequired, UUID blockedUnit, String policyVersion) {
        public Assessment { causes = Map.copyOf(causes); }
    }
    public interface Policy {
        String version();
        int score(Input in);
        Severity minimum(Input in);
    }

    public static final class DefaultPolicy implements Policy {
        public String version() { return "impact-v1"; }
        public int score(Input in) {
            var f = in.factors();
            int dep = switch (f.dependency()) {
                case HARD -> 10; case DATA, SEMANTIC -> 7; case SOFT -> 3; case PROVENANCE -> 1;
            };
            int execution = switch (f.status()) {
                case ABORTED, RELEASED, EXPIRED -> 0;
                case RESERVED -> 1;
                default -> 5;
            };
            int reversal = switch (f.reversibility()) {
                case REVERSIBLE -> 0; case PARTIALLY_REVERSIBLE -> 10; case IRREVERSIBLE, UNKNOWN -> 20;
            };
            int effect = f.effects().stream().mapToInt(t -> switch (t) {
                case NONE -> 0;
                case INTERNAL_STATE_CHANGE, ARTIFACT_CREATION, ARTIFACT_MODIFICATION -> 4;
                case FILE_SYSTEM_CHANGE, SOURCE_CONTROL_CHANGE -> 8;
                default -> 15;
            }).max().orElse(0);
            int weighted = dep + execution + reversal + effect + Math.min(f.executions(), 5)
                    + Math.min(f.artifacts(), 5) + (15*f.business()+15*f.sensitivity()+10*f.cost())/100;
            int agent = switch (in.agentEstimate()) {
                case NONE -> 0; case LOW -> 15; case MEDIUM -> 40; case HIGH -> 65; case CRITICAL -> 100;
            };
            return Math.max(weighted, agent);
        }
        public Severity minimum(Input in) {
            if (in.criticalLoss()) return CRITICAL;
            if (in.unresolvedEffect() || in.compensationFailed() || in.factors().status() == ExecutionStatus.UNKNOWN)
                return HIGH;
            return NONE;
        }
    }
    private final Journal j;
    private final Duration window;
    private final Policy policy;
    public Impact(Journal j, Policy policy, Duration window) {
        this.j = j;
        this.policy = Objects.requireNonNull(policy);
        this.window = window;
        if (window.isNegative()) throw new IllegalArgumentException("Negative window");
    }

    public static UUID id(UUID target) { return Journal.key("impact/" + target); }

    public Assessment assess(UUID target, Input input) {
        var causes = new HashMap<>(current(target).causes());
        causes.put(input.rootCause(), input);
        return evaluate(target, causes);
    }

    public Assessment resolve(UUID target, UUID root) {
        var causes = new HashMap<>(current(target).causes());
        causes.remove(root);
        return evaluate(target, causes);
    }

    public Assessment current(UUID target) {
        return j.find(id(target), Assessment.class).orElse(new Assessment(target, Map.of(), 0, NONE, NONE,
                null, false, null, policy.version()));
    }

    public Assessment refresh(UUID target) { return evaluate(target, current(target).causes()); }

    private Assessment evaluate(UUID target, Map<UUID, Input> causes) {
        var unit = j.require(target, Hierarchy.Unit.class);
        var prev = current(target);
        int total = 0, max = 0;
        Severity floor = NONE;
        for (var cause : causes.values()) {
            int score = policy.score(cause);
            if (score < 0 || score > 100) throw new IllegalArgumentException("Invalid risk score");
            max = Math.max(max, score);
            total = Math.min(1000, total + score);
            floor = higher(floor, policy.minimum(cause));
        }
        int score = Math.min(100, max + (total-max)/3);
        var calculated = higher(floor, score >= 85 ? CRITICAL : score >= 60 ? HIGH :
                score >= 35 ? MEDIUM : score > 0 ? LOW : NONE);
        var effective = calculated;
        Instant since = null;
        if (calculated.compareTo(prev.effective()) < 0) {
            since = prev.stableSince() != null && prev.calculated() == calculated ? prev.stableSince() : j.now();
            if (j.now().isBefore(since.plus(window))) effective = prev.effective();
            else since = null;
        }
        boolean latch = prev.approvalRequired() || effective == CRITICAL;
        UUID block = latch && unit.scope() == TASK ? unit.owner() : latch || effective == HIGH ? target : null;
        var next = new Assessment(target, causes, score, calculated, effective, since, latch, block, policy.version());
        if (!next.equals(prev)) {
            moveHold(prev, next);
            j.put(id(target), "IMPACT_REASSESSED", next);
        }
        return next;
    }

    public void approve(UUID target, String reviewer, String evidence) {
        var a = current(target);
        if (!a.approvalRequired() || a.effective() == CRITICAL || a.stableSince() != null)
            throw new IllegalStateException("No stabilized critical hold");
        var approval = new Hierarchy.Approval(reviewer, evidence, id(target), j.now());
        var next = new Assessment(target, a.causes(), a.score(), a.calculated(), a.effective(), null, false,
                a.effective() == HIGH ? target : null, policy.version());
        moveHold(a, next);
        j.put(UUID.randomUUID(), "RESUME_APPROVED", approval);
        j.put(id(target), "CRITICAL_HOLD_CLEARED", next);
    }

    private void moveHold(Assessment old, Assessment next) {
        var previous = suspended(old);
        var current = suspended(next);
        var hierarchy = new Hierarchy(j);
        for (var unit : previous) if (!current.contains(unit)) hierarchy.hold(unit, id(old.target()), false);
        for (var unit : current) if (!previous.contains(unit)) hierarchy.hold(unit, id(next.target()), true);
    }

    private Set<UUID> suspended(Assessment a) {
        if (a.blockedUnit() == null) return Set.of();
        if (a.approvalRequired()) return Set.of(a.blockedUnit());
        var tasks = new HashSet<UUID>();
        a.causes().values().forEach(input -> tasks.addAll(input.tasks()));
        return tasks.isEmpty() ? Set.of(a.blockedUnit()) : tasks;
    }
    private static Severity higher(Severity a, Severity b) { return a.compareTo(b) > 0 ? a : b; }
}
