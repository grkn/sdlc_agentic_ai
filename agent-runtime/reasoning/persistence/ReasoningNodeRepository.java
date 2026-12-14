package reasoning.persistence;

import recovery.Journal;
import java.util.*;
import reasoning.domain.ReasoningNode;

/** Read the graph from the same checkpoint as the frontier. */
public record ReasoningNodeRepository(Journal journal) {
    public List<ReasoningNode> children(UUID sessionId, UUID parent) {
        return new SearchStateRepository(journal).load(sessionId).nodes.stream()
                .filter(n -> n.candidate.parents().contains(parent)).toList();
    }
    public List<ReasoningNode> ancestry(UUID sessionId, UUID id) {
        var state = new SearchStateRepository(journal).load(sessionId);
        var pending = new ArrayDeque<>(state.node(id).candidate.parents());
        var result = new LinkedHashMap<UUID,ReasoningNode>();
        while (!pending.isEmpty()) {
            var node = state.node(pending.remove());
            if (result.putIfAbsent(node.id(),node) == null) pending.addAll(node.candidate.parents());
        }
        return List.copyOf(result.values());
    }
}
