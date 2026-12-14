package recovery.planning;

import java.util.*;
import static recovery.planning.RecoveryPlan.*;

/** Preserve only identical subgraphs. Never turn in-flight work into a fresh dispatch. */
public final class ReplanningEngine {
    public Map<UUID, Receipt> retain(RecoveryPlan previous, Map<UUID, Action> next) {
        var changed = new HashSet<UUID>();
        for (var a : next.values()) {
            if (!a.equals(previous.actions().get(a.id()))) changed.add(a.id());
        }
        return retain(previous, next, affected(next, changed));
    }

    public Set<UUID> affected(Map<UUID, Action> next, Set<UUID> roots) {
        var changed = new HashSet<>(roots);
        var dependents = new HashMap<UUID, List<UUID>>();
        for (var a : next.values()) {
            for (var parent : a.prerequisites())
                dependents.computeIfAbsent(parent, k -> new ArrayList<>()).add(a.id());
        }
        var queue = new ArrayDeque<>(changed);
        while (!queue.isEmpty()) {
            for (var child : dependents.getOrDefault(queue.remove(), List.of()))
                if (changed.add(child)) queue.add(child);
        }
        return Set.copyOf(changed);
    }

    private Map<UUID, Receipt> retain(RecoveryPlan previous, Map<UUID, Action> next, Set<UUID> changed) {
        var kept = new HashMap<UUID, Receipt>();
        previous.results().forEach((id, receipt) -> {
            if (next.containsKey(id) && !changed.contains(id)) kept.put(id, receipt);
            else if (receipt.status() == Status.RUNNING)
                throw new IllegalStateException("Reconcile the in-flight action before replacement");
        });
        return kept;
    }
}
