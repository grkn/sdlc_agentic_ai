package domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public record AgentEvent(
        UUID eventId,
        UUID taskId,
        long sequence,
        EventType type,
        int schemaVersion,
        Instant occurredAt,
        JsonNode payload
) {
    public static final int CURRENT_SCHEMA_VERSION = 1;
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public AgentEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(type, "type");
        // Match PostgreSQL TIMESTAMPTZ precision in both event stores.
        occurredAt = Objects.requireNonNull(occurredAt, "occurredAt").truncatedTo(ChronoUnit.MICROS);
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("Schema version must be positive");
        }
        payload = Objects.requireNonNull(payload, "payload").deepCopy();
    }

    @Override
    public JsonNode payload() {
        return payload.deepCopy();
    }

    public static AgentEvent create(AgentState state, EventType type, Map<String, Object> payload) {
        return new AgentEvent(UUID.randomUUID(), state.taskId(), state.version() + 1,
                type, CURRENT_SCHEMA_VERSION, Instant.now(), JSON.valueToTree(payload));
    }
}
