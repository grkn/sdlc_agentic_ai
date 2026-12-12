package state;

import com.fasterxml.jackson.databind.ObjectMapper;
import domain.AgentEvent;
import domain.EventType;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class PostgreSqlEventStore implements EventStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Connection connection;

    /** The caller owns this worker's connection and closes it before shutting down the server. */
    public PostgreSqlEventStore(Connection connection) {
        this.connection = connection;
        try {
            if (!connection.getAutoCommit()) {
                throw new IllegalArgumentException("Event writes require an auto-commit connection");
            }
            EventSchema.initialize(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot initialize PostgreSQL event store", e);
        }
    }

    @Override
    public synchronized void append(AgentEvent event, long expectedVersion) {
        EventStore.validateSequence(event, expectedVersion);
        try {
            String payload = JSON.writeValueAsString(event.payload());
            JdbcTransaction.run(connection, () -> {
                if (expectedVersion == 0) {
                    createStreamIfAbsent(event.taskId());
                }
                advanceVersion(event.taskId(), expectedVersion);
                insertEvent(event, payload);
            });
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("Cannot append event " + event.eventId(), e);
        }
    }

    private void createStreamIfAbsent(UUID taskId) throws SQLException {
        try (var sql = connection.prepareStatement("""
                INSERT INTO agent_stream(task_id) VALUES (?)
                ON CONFLICT (task_id) DO NOTHING
                """)) {
            sql.setObject(1, taskId);
            sql.executeUpdate();
        }
    }

    private void advanceVersion(UUID taskId, long expectedVersion) throws SQLException {
        try (var sql = connection.prepareStatement("""
                UPDATE agent_stream SET version = version + 1
                WHERE task_id = ? AND version = ?
                """)) {
            sql.setObject(1, taskId);
            sql.setLong(2, expectedVersion);
            if (sql.executeUpdate() == 0) {
                throw new ConcurrencyConflictException(taskId, expectedVersion);
            }
        }
    }

    private void insertEvent(AgentEvent event, String payload) throws SQLException {
        try (var sql = connection.prepareStatement("""
                INSERT INTO agent_event(event_id, task_id, sequence, event_type, schema_version, occurred_at, payload)
                VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """)) {
            sql.setObject(1, event.eventId());
            sql.setObject(2, event.taskId());
            sql.setLong(3, event.sequence());
            sql.setString(4, event.type().name());
            sql.setInt(5, event.schemaVersion());
            sql.setObject(6, event.occurredAt().atOffset(ZoneOffset.UTC));
            sql.setString(7, payload);
            if (sql.executeUpdate() != 1) {
                throw new SQLException("Event insert did not write exactly one row");
            }
        }
    }

    @Override
    public synchronized List<AgentEvent> getEvents(UUID taskId) {
        var events = new ArrayList<AgentEvent>();
        try (var sql = connection.prepareStatement(
                "SELECT * FROM agent_event WHERE task_id = ? ORDER BY sequence")) {
            sql.setObject(1, taskId);
            try (var rows = sql.executeQuery()) {
                while (rows.next()) {
                    events.add(new AgentEvent(rows.getObject("event_id", UUID.class), taskId,
                            rows.getLong("sequence"), EventType.valueOf(rows.getString("event_type")),
                            rows.getInt("schema_version"),
                            rows.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                            JSON.readTree(rows.getString("payload"))));
                }
            }
            return List.copyOf(events);
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("Cannot load task " + taskId, e);
        }
    }
}
