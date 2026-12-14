package planner;

import recovery.Hierarchy;
import recovery.RecoveryCoordinator;
import recovery.planning.*;
import state.StateManager;
import java.util.*;
import java.util.function.Function;

/** The host drives one observation cycle at a time. Only committed claims can reach tools. */
public final class HybridPlanner {
    public record TaskGoal(UUID task, String goal, domain.TaskStatus status, Set<UUID> holds) {}
    public record WorkflowGoal(UUID workflow, String name, Hierarchy.Status status, List<TaskGoal> tasks) {}
    public record GlobalPlan(UUID project, String name, List<WorkflowGoal> workflows,
                             List<Hierarchy.Dependency> dependencies) {}
    public record Reflection(List<PlanAttempt> attempts, Map<String, Long> failureCounts,
                             Set<UUID> alternativesRequired, List<FailureMemory.Entry> memory,
                             Map<UUID, LoopDetector.Signal> activeLoops) {}
    public record Observation(GlobalPlan global, RecoveryPlan plan, List<RecoveryPlan.Action> ready,
                              Reflection reflection) {}

    private final RecoveryCoordinator control;
    private final StateManager states;

    public HybridPlanner(RecoveryCoordinator control, StateManager states) {
        this.control = control;
        this.states = states;
    }

    public GlobalPlan global() { return global(control.read()); }

    private GlobalPlan global(recovery.Journal j) {
        var hierarchy = new Hierarchy(j);
        var project = j.require(j.project(), Hierarchy.Unit.class);
        var workflows = new LinkedHashMap<UUID, Hierarchy.Unit>();
        var tasks = new HashMap<UUID, List<TaskGoal>>();
        for (var id : j.ids(Hierarchy.Unit.class)) {
            var unit = j.require(id, Hierarchy.Unit.class);
            if (unit.scope() == Hierarchy.Scope.WORKFLOW) workflows.put(id, unit);
            if (unit.scope() == Hierarchy.Scope.TASK) {
                var task = states.load(id);
                tasks.computeIfAbsent(unit.owner(), ignored -> new ArrayList<>()).add(
                        new TaskGoal(id, task.goal(), task.agentState().status(), hierarchy.holds(id)));
            }
        }
        var goals = workflows.entrySet().stream().map(w -> new WorkflowGoal(w.getKey(), w.getValue().name(),
                w.getValue().status(), List.copyOf(tasks.getOrDefault(w.getKey(), List.of())))).toList();
        return new GlobalPlan(j.project(), project.name(), goals, j.all(Hierarchy.Dependency.class).toList());
    }

    @FunctionalInterface
    public interface TaskPlanner {
        List<RecoveryPlan.Action> decompose(WorkflowGoal workflow, TaskGoal task);
    }

    /** Expand the registered project hierarchy into a single policy-checked DAG. */
    public RecoveryPlan plan(UUID id, RecoveryBudget budget, TaskPlanner planner) {
        return control.write(id, j -> {
            var hierarchy = global(j);
            var actions = new ArrayList<RecoveryPlan.Action>();
            for (var workflow : hierarchy.workflows()) {
                if (workflow.status() != Hierarchy.Status.ACTIVE) continue;
                for (var task : workflow.tasks()) {
                    if (task.status() == domain.TaskStatus.COMPLETED || !task.holds().isEmpty()) continue;
                    for (var action : planner.decompose(workflow, task)) {
                        if (!task.task().equals(action.subject()))
                            throw new IllegalArgumentException("Action belongs to a different task");
                        actions.add(action);
                    }
                }
            }
            return control.planner(j).plan(id, budget, actions);
        });
    }

    public Observation observe(UUID id) {
        var j = control.read();
        var plan = j.require(id, RecoveryPlan.class);
        var history = control.planner(j).history(id);
        var memory = new FailureMemory(j).history(id);
        var counts = new HashMap<String, Long>();
        var loops = new HashMap<UUID, LoopDetector.Signal>();
        if (memory.isEmpty()) {
            for (var a : history) if (a.failureSignature() != null) counts.merge(a.failureSignature(), 1L, Long::sum);
        }
        for (var entry : memory) {
            if (entry.signature() != null) counts.merge(entry.signature(), 1L, Long::sum);
            var receipt = plan.results().get(entry.actionId());
            if (receipt != null && receipt.attemptId().equals(entry.deliveryId())
                    && receipt.status() == RecoveryPlan.Status.WAITING_FOR_HUMAN
                    && entry.signal() != LoopDetector.Signal.NONE) loops.put(entry.actionId(), entry.signal());
        }
        var alternatives = new HashSet<UUID>();
        plan.results().forEach((key, receipt) -> {
            if (receipt.status() == RecoveryPlan.Status.ALTERNATIVE) alternatives.add(key);
        });
        var reflection = new Reflection(history, Map.copyOf(counts), Set.copyOf(alternatives), memory, Map.copyOf(loops));
        return new Observation(global(j), plan, plan.ready(j.now()), reflection);
    }

    /** ReAct: select a permitted local action from observations, execute once, then reload its receipt. */
    public Observation step(UUID id, Function<Observation, UUID> select,
                            Function<RecoveryPlan.Action, RecoveryCoordinator.Result> act) {
        var before = observe(id);
        if (before.ready().isEmpty()) return before;
        var key = select.apply(before);
        if (before.ready().stream().noneMatch(a -> a.id().equals(key)))
            throw new IllegalArgumentException("Selection is outside the ready set");
        control.dispatch(before.plan(), key, act);
        return observe(id);
    }

    /** Only the proposed method changes. Preconditions, subject, dependencies and budget stay mandatory. */
    public RecoveryPlan revise(Observation observed, Map<UUID, String> alternatives) {
        var plan = observed.plan();
        var changes = Map.copyOf(alternatives);
        if (changes.isEmpty() || !observed.reflection().alternativesRequired().containsAll(changes.keySet()))
            throw new IllegalArgumentException("Select failed actions that require another strategy");
        return control.write(plan.id(), j -> {
            if (!j.require(plan.id(), RecoveryPlan.class).equals(plan))
                throw new IllegalStateException("Reobserve the changed plan before revising it");
            var actions = plan.actions().values().stream().map(a -> changes.containsKey(a.id())
                    ? new RecoveryPlan.Action(a.id(), a.kind(), a.subject(), a.prerequisites(),
                            a.severity(), a.inputVersion(), changes.get(a.id())) : a).toList();
            return control.planner(j).plan(plan.id(), plan.budget(), actions);
        });
    }
}
