package context;

import artifact.Artifact;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import decision.ResourceChangedEvent;
import domain.Action;
import domain.Agent;
import domain.AgentEvent;
import domain.AgentRuntimeState;
import domain.ContextAwareAgent;
import domain.ContextDependency;
import domain.ContextSnapshot;
import domain.EventType;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;

/** Rebuilt from one task's ordered event stream. Resource revisions are independent of stream versions. */
public final class ContextManager {
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final Map<String, ContextDependency> resources = new HashMap<>();
    private final Map<String, Object> values = new HashMap<>();
    private final Map<Action, ContextSnapshot> snapshots = new HashMap<>();

    private final Consumer<ResourceChangedEvent> changes;

    public ContextManager() {
        this(null);
    }

    public ContextManager(Consumer<ResourceChangedEvent> changes) {
        this.changes = changes;
    }

    private void track(AgentEvent event, ContextDependency dependency) {
        var previous = resources.put(dependency.resourceId(), dependency);
        if (changes != null) {
            changes.accept(new ResourceChangedEvent(event.eventId(), dependency.resourceId(),
                    previous == null ? 0 : previous.version(), dependency.version(), event.occurredAt()));
        }
    }

    public void apply(AgentEvent event) {
        if (event.type() == EventType.ARTIFACT_STORED) {
            var artifact = Artifact.fromEvent(event);
            var ref = artifact.reference();
            String key = Artifact.resourceId(artifact.name());
            var prior = resources.get(key);
            if (ref.version() != (prior == null ? 1 : prior.version() + 1)) {
                throw new IllegalStateException("Invalid version for " + key);
            }
            track(event, new ContextDependency(key, ref.version(), ref.contentHash()));
            values.put(key, artifact);
            return;
        }
        var payload = event.payload();
        var outputs = payload.path("outputs");
        if (outputs.isObject()) {
            outputs.fields().forEachRemaining(field -> update(event, field.getKey(), field.getValue()));
        }
        if (event.type().endsAction()) {
            Action action;
            try {
                action = Action.valueOf(payload.path("action").asText());
            } catch (IllegalArgumentException unknownAction) {
                snapshots.clear();
                return;
            }
            snapshots.remove(action);
            readSnapshot(event).ifPresent(snapshot -> snapshots.put(action, snapshot));
        }
    }

    private void update(AgentEvent event, String key, JsonNode node) {
        Object value = immutableValue(node);
        String hash = hash(value);
        var previous = resources.get(key);
        if (previous == null || !previous.contentHash().equals(hash)) {
            long version = previous == null ? 1 : previous.version() + 1;
            track(event, new ContextDependency(key, version, hash));
            values.put(key, value);
        }
    }

    private static Object immutableValue(JsonNode node) {
        if (node.isObject()) {
            Map<String, Object> object = new HashMap<>();
            node.fields().forEachRemaining(field -> object.put(field.getKey(), immutableValue(field.getValue())));
            return Collections.unmodifiableMap(object);
        }
        if (node.isArray()) {
            return java.util.stream.StreamSupport.stream(node.spliterator(), false)
                    .map(ContextManager::immutableValue).toList();
        }
        return JSON.convertValue(node, Object.class);
    }

    public static String hash(Object value) {
        try {
            byte[] content = JSON.writeValueAsBytes(value);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException | JsonProcessingException e) {
            throw new IllegalStateException("Cannot fingerprint context resource", e);
        }
    }

    public Map<String, Object> values() {
        return Map.copyOf(values);
    }

    public Map<String, ContextDependency> resources() {
        return Map.copyOf(resources);
    }

    public Map<Action, ContextSnapshot> snapshots() {
        return Map.copyOf(snapshots);
    }

    public static Optional<ContextSnapshot> readSnapshot(AgentEvent event) {
        JsonNode node = event.payload().path("contextSnapshot");
        if (!node.isObject()) {
            return Optional.empty();
        }
        try {
            var snapshot = JSON.treeToValue(node, ContextSnapshot.class);
            if (!snapshot.taskId().equals(event.taskId()) || snapshot.stateVersion() >= event.sequence()
                    || !snapshot.agentId().equals(event.payload().path("agentName").asText())) {
                return Optional.empty();
            }
            return Optional.of(snapshot);
        } catch (JsonProcessingException invalidSnapshot) {
            return Optional.empty();
        }
    }

    public static List<String> changedResources(ContextSnapshot snapshot, AgentRuntimeState current) {
        if (!snapshot.taskId().equals(current.taskId()) || snapshot.stateVersion() > current.agentState().version()) {
            throw new IllegalArgumentException("Snapshot belongs to a different task or a future state");
        }
        return snapshot.dependencies().stream()
                .filter(dep -> !current.sharedContext().containsKey(dep.resourceId())
                        || !dep.equals(current.resources().get(dep.resourceId())))
                .map(ContextDependency::resourceId)
                .toList();
    }

    public static boolean canReuse(ContextSnapshot snapshot, AgentRuntimeState current, Agent agent, Action action) {
        if (snapshot == null || !(agent instanceof ContextAwareAgent managed)
                || !snapshot.taskId().equals(current.taskId()) || !agent.getName().equals(snapshot.agentId())
                || !action.role().equals(snapshot.agentId()) || snapshot.stateVersion() > current.agentState().version()) {
            return false;
        }
        var required = managed.dependencies(action);
        if (required.isEmpty() || !changedResources(snapshot, current).isEmpty()) {
            return false;
        }
        var captured = snapshot.dependencies().stream().map(ContextDependency::resourceId).toList();
        return captured.containsAll(required);
    }

    /** Includes declared inputs and any additional keys read during this execution. */
    public static final class Inputs extends AbstractMap<String, Object> {
        private final AgentRuntimeState state;
        private final String agentId;
        private final Map<String, Object> inputs;
        private final Set<String> keys = new TreeSet<>();
        private boolean complete;

        public Inputs(AgentRuntimeState state, Agent agent, Action action) {
            this.state = state;
            this.agentId = agent.getName();
            var input = new HashMap<>(state.sharedContext());
            input.put("action", action.name());
            input.put("targetStatus", action.target());
            inputs = Map.copyOf(input);
            if (agent instanceof ContextAwareAgent managed) {
                keys.addAll(managed.dependencies(action));
                complete = !keys.isEmpty();
            }
        }

        @Override
        public Object get(Object key) {
            if (key instanceof String name && !name.equals("action") && !name.equals("targetStatus")) {
                keys.add(name);
            }
            return inputs.get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            return get(key) != null;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            // A scan can depend on the absence of future keys. Its coverage cannot be proven.
            complete = false;
            return inputs.entrySet();
        }

        public Optional<ContextSnapshot> snapshot() {
            if (!complete || !inputs.keySet().containsAll(keys) || !state.resources().keySet().containsAll(keys)) {
                return Optional.empty();
            }
            return Optional.of(new ContextSnapshot(UUID.randomUUID(), state.taskId(), state.agentState().version(),
                    agentId, keys.stream().map(state.resources()::get).toList(), Instant.now()));
        }
    }
}
