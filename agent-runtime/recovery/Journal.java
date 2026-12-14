package recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.*;
import java.util.*;
import java.util.stream.Stream;

/** One consistent project read. Each subject has its own sequence. Commit uses a project read watermark. */
public final class Journal {
    public record Entry(UUID eventId, UUID subject, long sequence, String type, String model, JsonNode data,
                        UUID correlationId, UUID causationId, Instant occurredAt) {}
    public static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final UUID project;
    private final RecoveryStore store;
    private final long revision;
    private final List<Entry> pending = new ArrayList<>();
    private final Map<UUID, Entry> latest = new LinkedHashMap<>();
    private final UUID correlation;
    private final Instant now;

    public Journal(RecoveryStore store, UUID project, Clock clock, UUID correlation) {
        this.store = store;
        this.project = project;
        this.correlation = Objects.requireNonNull(correlation);
        now = clock.instant();
        var events = store.history(project);
        revision = events.size();
        for (var e : events) {
            if (e.sequence() != version(e.subject()) + 1) throw new IllegalStateException("Broken recovery stream");
            latest.put(e.subject(), e);
        }
    }

    public UUID project() { return project; }
    public void indexStrategies(Set<String> strategies) { store.indexStrategies(project, strategies); }
    public Map<String,Double> similarities(String query, Set<String> candidates) {
        return store.similarities(project, query, candidates);
    }
    public Instant now() { return now; }
    public long version(UUID id) { return latest.containsKey(id) ? latest.get(id).sequence() : 0; }

    public <T> Optional<T> find(UUID id, Class<T> type) {
        var e = latest.get(id);
        if (e == null || !type.getName().equals(e.model())) return Optional.empty();
        return Optional.of(JSON.convertValue(e.data(), type));
    }

    public <T> T require(UUID id, Class<T> type) {
        return find(id, type).orElseThrow(() -> new IllegalArgumentException("Missing " + type.getSimpleName() + " " + id));
    }

    public Set<UUID> ids(Class<?> type) {
        var ids = new LinkedHashSet<UUID>();
        latest.forEach((id,e) -> { if (type.getName().equals(e.model())) ids.add(id); });
        return Collections.unmodifiableSet(ids);
    }

    public <T> Stream<T> all(Class<T> type) {
        return latest.values().stream().filter(e -> e.model().equals(type.getName()))
                .map(e -> JSON.convertValue(e.data(), type));
    }

    public void put(UUID id, String event, Object value) {
        var prev = latest.get(Objects.requireNonNull(id));
        var model = value.getClass().getName();
        if (prev != null && !prev.model().equals(model)) throw new IllegalArgumentException("Subject type changed");
        var cause = pending.isEmpty() ? correlation : pending.getLast().eventId();
        var e = new Entry(UUID.randomUUID(), id, version(id) + 1, event, model,
                JSON.valueToTree(value), correlation, cause, now);
        latest.put(id, e);
        pending.add(e);
    }

    public void commit() {
        if (!pending.isEmpty()) store.commit(project, revision, List.copyOf(pending));
    }

    public static UUID key(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
