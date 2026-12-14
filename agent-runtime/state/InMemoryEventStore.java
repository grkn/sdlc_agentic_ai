package state;

import domain.AgentEvent;
import execution.ExecutionReservation;
import execution.ExecutionReservationStore;
import execution.FencingToken;
import java.time.Clock;
import java.util.Optional;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.UUID;

public final class InMemoryEventStore implements EventStore, ExecutionReservationStore, recovery.RecoveryStore {
    private final Map<UUID, List<recovery.Journal.Entry>> recoveryStreams = new HashMap<>();
    private final Map<UUID, UUID> owners = new HashMap<>();

    public synchronized Optional<UUID> projectOf(UUID task) { return Optional.ofNullable(owners.get(task)); }

    public synchronized List<recovery.Journal.Entry> history(UUID project) {
        return recoveryStreams.getOrDefault(project, List.of()).stream()
                .map(e -> recovery.Journal.JSON.convertValue(e, recovery.Journal.Entry.class)).toList();
    }

    public synchronized void commit(UUID project, long revision, List<recovery.Journal.Entry> changes) {
        var stream = recoveryStreams.computeIfAbsent(project, ignored -> new ArrayList<>());
        if (stream.size() != revision) throw new ConcurrencyConflictException(project, revision);
        var attached = new HashSet<UUID>();
        for (var e : changes) {
            if (e.type().equals("TASK_ATTACHED") && (owners.containsKey(e.subject()) || !attached.add(e.subject()))) {
                throw new IllegalStateException("Task already attached");
            }
        }
        attached.forEach(id -> owners.put(id, project));
        stream.addAll(changes);
    }

    private final Map<UUID, ExecutionReservation> reservations = new HashMap<>();
    private final Clock clock;
    private long fence;

    public InMemoryEventStore() { this(Clock.systemUTC()); }

    private final recovery.planning.StrategyVectorStore vectors;

    public InMemoryEventStore(Clock clock) { this(clock, null); }

    public InMemoryEventStore(Clock clock, recovery.planning.StrategyVectorStore vectors) {
        this.clock = clock;
        this.vectors = vectors;
    }

    @Override
    public void indexStrategies(UUID project, Set<String> strategies) {
        if (vectors != null) vectors.index(project, strategies);
    }

    @Override
    public Map<String, Double> similarities(UUID project, String query, Set<String> candidates) {
        return vectors == null ? recovery.RecoveryStore.super.similarities(project, query, candidates)
                : vectors.scores(project, query, candidates);
    }

    @Override
    public synchronized Optional<ExecutionReservation> reservation(UUID executionId) {
        return Optional.ofNullable(reservations.get(executionId));
    }

    @Override
    public synchronized ExecutionReservation transition(UUID task, UUID execution, Long expectedVersion,
                                                         AgentEvent result, Transition change) {
        if (expectedVersion != null && streams.getOrDefault(task, List.of()).size() != expectedVersion) {
            throw new ConcurrencyConflictException(task, expectedVersion);
        }
        var next = change.apply(reservations.get(execution), clock.instant(), new FencingToken(++fence));
        next = recovery.Hierarchy.guardTransition(this, reservations.get(execution), next, result);
        if (result != null) {
            append(result, expectedVersion);
        }
        reservations.put(execution, next);
        return next;
    }

    private final Map<UUID, List<AgentEvent>> streams = new HashMap<>();

    private final Set<UUID> eventIds = new HashSet<>();

    @Override
    public synchronized void append(AgentEvent event, long expectedVersion) {
        EventStore.validateSequence(event, expectedVersion);
        if (event.type().startsAction() || event.type() == domain.EventType.RETRY_REQUESTED) {
            recovery.Hierarchy.guard(this, event.taskId());
        }
        List<AgentEvent> stream = streams.computeIfAbsent(event.taskId(), key -> new ArrayList<>());
        if (expectedVersion != stream.size()) {
            throw new ConcurrencyConflictException(event.taskId(), expectedVersion);
        }
        if (!eventIds.add(event.eventId())) {
            throw new IllegalStateException("Duplicate event " + event.eventId());
        }
        stream.add(event);
    }

    @Override
    public synchronized List<AgentEvent> getEvents(UUID taskId) {
        return List.copyOf(streams.getOrDefault(taskId, List.of()));
    }
}
