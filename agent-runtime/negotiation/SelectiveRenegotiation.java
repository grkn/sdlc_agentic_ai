package negotiation;

import decision.DecisionDependencyGraph;
import decision.DecisionStatus;
import decision.RevalidationEngine;
import decision.DependencyType;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Revisit the accepted round with its author and voters. Resolve invalid parents first. */
public record SelectiveRenegotiation(UUID previousDecision, Set<String> participants,
                                     Map<String, DependencyType> dependencyTypes) {
    public SelectiveRenegotiation {
        participants = Set.copyOf(participants);
        dependencyTypes = Map.copyOf(dependencyTypes);
    }

    public Set<String> inputs() {
        return dependencyTypes.keySet();
    }

    static SelectiveRenegotiation plan(NegotiationLog log, UUID previous) {
        var review = RevalidationEngine.replay(log.taskId(), log.stream());
        var node = review.graph().require(previous);
        var status = review.result().validity().get(previous);
        if (status != DecisionStatus.INVALIDATED && status != DecisionStatus.STALE) {
            throw new IllegalStateException("Only invalidated or stale decisions need renegotiation");
        }
        var inputs = new HashMap<String, DependencyType>();
        node.dependencies().forEach(dep -> inputs.put(dep.dependencyId(), dep.dependencyType()));
        for (var parent : node.parents()) {
            var current = parent;
            while (review.result().validity().get(current) != DecisionStatus.VALID) {
                var target = current;
                current = review.graph().nodes().entrySet().stream()
                        .filter(entry -> target.equals(entry.getValue().replaces()))
                        .map(Map.Entry::getKey).findFirst()
                        .orElseThrow(() -> new IllegalStateException("Renegotiate parent first: " + target));
            }
            var type = inputs.remove(DecisionDependencyGraph.key(parent));
            inputs.put(DecisionDependencyGraph.key(current), type);
        }
        return new SelectiveRenegotiation(previous, node.participants(), inputs);
    }
}
