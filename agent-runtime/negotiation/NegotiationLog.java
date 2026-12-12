package negotiation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import domain.AgentEvent;
import domain.EventType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import negotiation.NegotiationSession.Status;
import state.EventStore;

/** A single read of the task stream, used for both validation and the expected append version. */
record NegotiationLog(UUID taskId, List<AgentEvent> stream) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);

    private record Entry(UUID negotiationId, NegotiationMessage message, NegotiationBudget budget,
                         long tokensUsed, Status status, ConflictResolver.Cause cause) {}

    NegotiationLog {
        if (stream.isEmpty() || stream.getFirst().type() != EventType.TASK_CREATED) {
            throw new IllegalArgumentException("Unknown task " + taskId);
        }
    }

    void validateOpening(UUID decisionId) {
        for (var event : stream) {
            if (event.type() == EventType.NEGOTIATION_MESSAGE
                    && decisionId.toString().equals(event.payload().path("message").path("decisionId").asText())) {
                throw new IllegalStateException("The decision already has a negotiation");
            }
        }
    }

    boolean alreadyRecorded(NegotiationMessage message) {
        for (var event : stream) {
            if (event.eventId().equals(message.messageId())) {
                if (event.type() == EventType.NEGOTIATION_MESSAGE
                        && message.equals(JSON.convertValue(event.payload(), Entry.class).message())) {
                    return true;
                }
                throw new IllegalArgumentException("Message ID already used with different content");
            }
        }
        return false;
    }

    Set<UUID> dueAt(Instant now) {
        var due = new HashSet<UUID>();
        for (var event : stream) {
            if (!event.type().negotiationEvent()) {
                continue;
            }
            var entry = JSON.convertValue(event.payload(), Entry.class);
            if (entry.status() != Status.OPEN) {
                due.remove(entry.negotiationId());
            } else if (entry.message().type() == NegotiationMessageType.PROPOSAL
                    && Duration.between(event.occurredAt(), now).compareTo(entry.budget().maxDuration()) >= 0) {
                due.add(entry.negotiationId());
            }
        }
        return due;
    }

    NegotiationSession replay(UUID negotiationId) {
        List<NegotiationMessage> messages = new ArrayList<>();
        Instant startedAt = null;
        Entry last = null;
        for (var event : stream) {
            if (!event.type().negotiationEvent()) {
                continue;
            }
            var data = event.payload();
            if (!negotiationId.toString().equals(data.path("negotiationId").asText())) {
                continue;
            }
            if (event.schemaVersion() != AgentEvent.CURRENT_SCHEMA_VERSION) {
                throw new IllegalStateException("Unsupported negotiation event schema " + event.schemaVersion());
            }
            last = JSON.convertValue(data, Entry.class);
            if (startedAt == null) {
                startedAt = event.occurredAt();
            }
            if (event.type() == EventType.NEGOTIATION_MESSAGE) {
                messages.add(last.message());
            }
        }
        if (last == null) {
            return null;
        }
        return new NegotiationSession(taskId, negotiationId, messages.getFirst().decisionId(), last.budget(),
                startedAt, last.tokensUsed(), messages, last.status(), last.cause());
    }

    void append(EventStore store, NegotiationSession session, NegotiationMessage message, Instant now) {
        long version = stream.getLast().sequence();
        var type = message == null ? EventType.NEGOTIATION_CLOSED : EventType.NEGOTIATION_MESSAGE;
        var id = message == null ? UUID.randomUUID() : message.messageId();
        var data = new Entry(session.negotiationId(), message, session.budget(), session.tokensUsed(),
                session.status(), session.cause());
        store.append(new AgentEvent(id, taskId, version + 1, type, AgentEvent.CURRENT_SCHEMA_VERSION,
                now, JSON.valueToTree(data)), version);
    }
}
