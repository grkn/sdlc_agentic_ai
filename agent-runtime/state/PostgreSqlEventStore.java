package state;

import com.fasterxml.jackson.databind.ObjectMapper;
import decision.ChangeImpactAnalyzer;
import domain.TaskIds;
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
import java.util.Optional;
import execution.ExecutionReservation;
import execution.ExecutionReservationStore;
import execution.FencingToken;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

public final class PostgreSqlEventStore implements EventStore, ExecutionReservationStore, recovery.RecoveryStore {
    public synchronized List<recovery.Journal.Entry> history(UUID project) {
        try { return PostgresRecovery.read(connection, project); }
        catch (SQLException e) { throw new IllegalStateException(e); }
    }

    public synchronized Optional<UUID> projectOf(UUID task) {
        try { return PostgresRecovery.owner(connection, task); }
        catch (SQLException e) { throw new IllegalStateException(e); }
    }

    public synchronized void commit(UUID project, long revision, List<recovery.Journal.Entry> changes) {
        try { PostgresRecovery.commit(connection, project, revision, changes); }
        catch (SQLException e) { throw new IllegalStateException(e); }
    }

    private void lockHierarchy(UUID task) throws SQLException {
        PostgresRecovery.lock(connection, task, true);
        var owner = projectOf(task);
        if (owner.isPresent()) PostgresRecovery.lock(connection, owner.get(), true);
    }

    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Connection connection;
    private final recovery.planning.StrategyVectorStore embeddings;

    @Override
    public synchronized void indexStrategies(UUID project, java.util.Set<String> strategies) {
        embeddings.index(project, strategies);
    }

    @Override
    public synchronized java.util.Map<String,Double> similarities(UUID project, String query, java.util.Set<String> candidates) {
        return embeddings.scores(project, query, candidates);
    }

    /** The caller owns this worker's connection and closes it before shutting down the server. */
    public PostgreSqlEventStore(Connection connection) {
        this(connection, new PostgresEmbeddings(connection));
    }

    public PostgreSqlEventStore(Connection connection, recovery.planning.StrategyVectorStore embeddings) {
        this.connection = connection;
        this.embeddings = java.util.Objects.requireNonNull(embeddings);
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
                if (event.type().startsAction() || event.type() == EventType.RETRY_REQUESTED) {
                    lockHierarchy(event.taskId());
                    recovery.Hierarchy.guard(this, event.taskId());
                }
                if (expectedVersion == 0) {
                    createStreamIfAbsent(event.taskId());
                }
                advanceVersion(event.taskId(), expectedVersion);
                insertEvent(event, payload);
                if (event.type() == EventType.NEGOTIATION_MESSAGE
                        && "ACCEPTED".equals(event.payload().path("status").asText())) {
                    DecisionProjection.append(connection, event.eventId());
                }
            });
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("Cannot append event " + event.eventId(), e);
        }
    }

    @Override
    public synchronized Optional<ExecutionReservation> reservation(UUID executionId) {
        try (var query = connection.prepareStatement("SELECT payload FROM execution_reservation WHERE execution_id=?")) {
            query.setObject(1, executionId);
            try (var row = query.executeQuery()) {
                return row.next() ? Optional.of(JSON.readValue(row.getString(1), ExecutionReservation.class))
                        : Optional.empty();
            }
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("Cannot read execution reservation", e);
        }
    }

    @Override
    public synchronized ExecutionReservation transition(UUID task, UUID execution, Long expectedVersion,
                                                         AgentEvent result, Transition change) {
        var committed = new ExecutionReservation[1];
        try {
            JdbcTransaction.run(connection, () -> {
                try (var lock = connection.prepareStatement("SELECT version FROM agent_stream WHERE task_id=? FOR UPDATE")) {
                    lock.setObject(1, task);
                    try (var row = lock.executeQuery()) {
                        if (!row.next()) throw new IllegalArgumentException("Unknown task " + task);
                        if (expectedVersion != null && row.getLong(1) != expectedVersion) {
                            throw new ConcurrencyConflictException(task, expectedVersion);
                        }
                    }
                }
                lockHierarchy(task);
                var previous = reservation(execution).orElse(null);
                try (var sql = connection.createStatement();
                     var row = sql.executeQuery("SELECT clock_timestamp(), nextval('execution_fence')")) {
                    row.next();
                    committed[0] = change.apply(previous, row.getObject(1, OffsetDateTime.class).toInstant(),
                            new FencingToken(row.getLong(2)));
                }
                committed[0] = recovery.Hierarchy.guardTransition(this, previous, committed[0], result);
                saveReservation(committed[0]);
                if (result != null) {
                    EventStore.validateSequence(result, expectedVersion);
                    advanceVersion(task, expectedVersion);
                    insertEvent(result, result.payload().toString());
                }
            });
            return committed[0];
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot update execution reservation", e);
        }
    }

    private void saveReservation(ExecutionReservation value) throws SQLException {
        try (var sql = connection.prepareStatement("""
                INSERT INTO execution_reservation
                  (execution_id, task_id, reservation_id, idempotency_key, fencing_token, status, expires_at, payload)
                VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                ON CONFLICT (execution_id) DO UPDATE SET
                    reservation_id=excluded.reservation_id, fencing_token=excluded.fencing_token,
                    status=excluded.status, expires_at=excluded.expires_at, payload=excluded.payload
                WHERE execution_reservation.task_id=excluded.task_id
                  AND execution_reservation.idempotency_key=excluded.idempotency_key
                """)) {
            sql.setObject(1, value.executionId());
            sql.setObject(2, value.taskId());
            sql.setObject(3, value.reservationId());
            sql.setString(4, value.idempotencyKey());
            sql.setLong(5, value.fencingToken());
            sql.setString(6, value.status().name());
            sql.setObject(7, value.expiresAt().atOffset(ZoneOffset.UTC));
            sql.setString(8, JSON.valueToTree(value).toString());
            if (sql.executeUpdate() != 1) throw new SQLException("Execution identity mismatch");
        }
    }

    @Override
    public ChangeImpactAnalyzer impactAnalyzer(String taskId) {
        var task = TaskIds.from(taskId);
        return resourceId -> {
            synchronized (this) {
                try {
                    return DecisionProjection.affected(connection, task, resourceId);
                } catch (SQLException failure) {
                    throw new IllegalStateException("Cannot analyze decision dependencies for " + task, failure);
                }
            }
        };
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
