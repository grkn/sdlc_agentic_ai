package decision;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import domain.ContextSnapshot;
import context.ContextManager;
import domain.AgentEvent;
import domain.ContextDependency;
import domain.EventType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Task-scoped projection of accepted decisions, indexed by resource and prerequisite decision. */
public final class DecisionDependencyGraph implements ChangeImpactAnalyzer {
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Map<UUID, AgentDecision> nodes;
    private final Map<String, Set<UUID>> dependents = new HashMap<>();

    public DecisionDependencyGraph(Collection<AgentDecision> decisions) {
        var ordered = new LinkedHashMap<UUID, AgentDecision>();
        for (var node : decisions) {
            if (ordered.putIfAbsent(node.decisionId(), node) != null) {
                throw new IllegalArgumentException("Duplicate decision");
            }
            for (var edge : node.dependencies()) {
                dependents.computeIfAbsent(edge.dependencyId(), ignored -> new HashSet<>()).add(node.decisionId());
            }
        }
        nodes = Collections.unmodifiableMap(ordered);
    }

    public Map<UUID, AgentDecision> nodes() { return nodes; }

    public static String key(UUID id) { return "decision:" + id; }

    public AgentDecision require(UUID id) {
        var decision = nodes.get(id);
        if (decision == null) {
            throw new IllegalArgumentException("Unknown accepted decision " + id);
        }
        return decision;
    }

    public record Impact(Set<UUID> direct, Set<UUID> indirect) {}

    public Impact analyze(String resourceId) {
        var direct = Set.copyOf(dependents.getOrDefault(resourceId, Set.of()));
        var indirect = new HashSet<>(findAffectedDecisions(resourceId));
        indirect.removeAll(direct);
        return new Impact(direct, Set.copyOf(indirect));
    }

    @Override
    public Set<UUID> findAffectedDecisions(String resourceId) {
        var visited = new HashSet<UUID>();
        var queue = new ArrayDeque<String>();
        queue.add(resourceId);
        while (!queue.isEmpty()) {
            for (UUID id : dependents.getOrDefault(queue.remove(), Set.of())) {
                if (visited.add(id)) {
                    queue.add(key(id));
                }
            }
        }
        return Set.copyOf(visited);
    }

    public static DecisionDependencyGraph replay(List<AgentEvent> events) {
        var nodes = new LinkedHashMap<UUID, AgentDecision>();
        var inputs = new HashMap<UUID, List<DecisionDependency>>();
        var snapshots = new HashMap<UUID, ContextSnapshot>();
        var evidence = new HashMap<UUID, List<String>>();
        var participants = new HashMap<UUID, Set<String>>();
        var replacements = new HashMap<UUID, UUID>();
        for (var event : events) {
            if (event.type() != EventType.NEGOTIATION_MESSAGE) {
                continue;
            }
            var entry = event.payload();
            var message = entry.required("message");
            var id = UUID.fromString(message.required("decisionId").asText());
            if (entry.hasNonNull("replaces")) {
                replacements.put(id, UUID.fromString(entry.get("replaces").asText()));
            }
            message.path("evidenceReferences").forEach(ref -> evidence.computeIfAbsent(id, unused -> new ArrayList<>()).add(ref.asText()));
            if (entry.hasNonNull("decisionSnapshot")) {
                snapshots.put(id, JSON.convertValue(entry.get("decisionSnapshot"), ContextSnapshot.class));
                var edges = new ArrayList<DecisionDependency>();
                for (var dep : entry.get("decisionSnapshot").required("dependencies")) {
                    var key = dep.required("resourceId").asText();
                    var explicitType = entry.path("dependencyTypes").path(key);
                    var type = explicitType.isTextual() ? DependencyType.valueOf(explicitType.asText())
                            : key.startsWith("decision:") ? DependencyType.HARD : DependencyType.DATA;
                    edges.add(new DecisionDependency(id, key, type, dep.required("version").longValue(),
                            dep.required("contentHash").asText()));
                }
                inputs.put(id, edges);
            }
            String sender = message.required("senderAgentId").asText();
            switch (message.required("type").asText()) {
                case "PROPOSAL", "COUNTER_PROPOSAL" -> participants.put(id, new HashSet<>(Set.of(sender)));
                case "ACCEPTANCE" -> participants.get(id).add(sender);
                default -> { }
            }
            if ("ACCEPTED".equals(entry.required("status").asText())) {
                var ref = new ContextDependency(key(id), event.sequence(), ContextManager.hash(event.eventId().toString()));
                var provenance = entry.hasNonNull("provenance")
                        ? JSON.convertValue(entry.get("provenance"), DecisionProvenance.class)
                        : DecisionProvenance.accepted(id, UUID.fromString(entry.required("negotiationId").asText()),
                                snapshots.get(id), evidence.getOrDefault(id, List.of()), null, event.occurredAt());
                var node = new AgentDecision(id, ref, inputs.getOrDefault(id, List.of()), provenance,
                        event.taskId(), event.eventId(), participants.get(id), replacements.get(id));
                if (!nodes.keySet().containsAll(node.parents())
                        || (node.replaces() != null && !nodes.containsKey(node.replaces()))
                        || nodes.putIfAbsent(id, node) != null) {
                    throw new IllegalStateException("Invalid decision graph");
                }
            }
        }
        return new DecisionDependencyGraph(nodes.values());
    }
}
