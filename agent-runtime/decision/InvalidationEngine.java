package decision;

import domain.ContextDependency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static decision.DecisionStatus.*;

public final class InvalidationEngine {
    public record Result(Map<UUID, DecisionStatus> validity, Map<String, ContextDependency> usable) {
        public Result {
            validity = Map.copyOf(validity);
            usable = Map.copyOf(usable);
        }
    }

    public Result evaluate(DecisionDependencyGraph graph, Map<String, ContextDependency> resources) {
        var usable = new HashMap<>(resources);
        usable.keySet().removeIf(key -> key.startsWith("decision:"));
        var validity = new HashMap<UUID, DecisionStatus>();
        var replaced = new java.util.HashSet<java.util.UUID>();
        graph.nodes().values().forEach(node -> {
            if (node.replaces() != null) replaced.add(node.replaces());
        });
        graph.nodes().forEach((id, node) -> {
            if (replaced.contains(id)) {
                validity.put(id, SUPERSEDED);
                return;
            }
            if (node.dependencies().isEmpty()) {
                validity.put(id, UNVERIFIED);
                return;
            }
            var changed = node.dependencies().stream()
                    .filter(dep -> !dep.matches(usable.get(dep.dependencyId())))
                    .map(DecisionDependency::dependencyId).toList();
            var status = classify(changed);
            validity.put(id, status);
            if (status == VALID) {
                usable.put(DecisionDependencyGraph.key(id), node.reference());
            }
        });
        return new Result(validity, usable);
    }

    public static DecisionStatus classify(List<String> changed) {
        if (changed.isEmpty()) {
            return VALID;
        }
        return changed.stream().allMatch(key -> key.startsWith("decision:")) ? STALE : INVALIDATED;
    }
}
