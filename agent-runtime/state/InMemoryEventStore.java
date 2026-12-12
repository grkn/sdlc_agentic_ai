package state;

import domain.AgentEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.UUID;

public final class InMemoryEventStore implements EventStore {
    private final Map<UUID, List<AgentEvent>> streams = new HashMap<>();

    private final Set<UUID> eventIds = new HashSet<>();

    @Override
    public synchronized void append(AgentEvent event, long expectedVersion) {
        EventStore.validateSequence(event, expectedVersion);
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
