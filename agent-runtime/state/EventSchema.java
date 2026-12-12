package state;

import domain.Action;
import domain.EventType;
import domain.TaskIds;
import domain.TaskStatus;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.UUID;

final class EventSchema {
    private EventSchema() {}

    private static final String CREATE_EVENT = """
            CREATE TABLE IF NOT EXISTS agent_event (
                event_id UUID PRIMARY KEY,
                task_id UUID NOT NULL,
                sequence BIGINT NOT NULL,
                event_type VARCHAR(100) NOT NULL,
                schema_version INT NOT NULL,
                occurred_at TIMESTAMPTZ NOT NULL,
                payload JSONB NOT NULL,
                UNIQUE (task_id, sequence),
                CHECK (sequence > 0)
            )
            """;

    private static final String CREATE_STREAM = """
            CREATE TABLE IF NOT EXISTS agent_stream (
                task_id UUID PRIMARY KEY,
                version BIGINT NOT NULL DEFAULT 0
            )
            """;

    static void initialize(Connection connection) throws SQLException {
        JdbcTransaction.run(connection, () -> {
            try (var sql = connection.createStatement()) {
                // Serialize first-time installation and migration, without blocking normal event appends.
                sql.execute("SELECT pg_advisory_xact_lock(hashtext(current_schema()), hashtext('sdlc-event-schema'))");
                PostgresRecovery.install(sql);
                sql.executeUpdate("CREATE SEQUENCE IF NOT EXISTS execution_fence AS BIGINT");
                sql.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS execution_reservation (
                            execution_id UUID PRIMARY KEY,
                            task_id UUID NOT NULL,
                            reservation_id UUID UNIQUE NOT NULL,
                            idempotency_key TEXT UNIQUE NOT NULL,
                            fencing_token BIGINT NOT NULL CHECK (fencing_token > 0),
                            status VARCHAR(40) NOT NULL,
                            expires_at TIMESTAMPTZ NOT NULL,
                            payload JSONB NOT NULL
                        )
                        """);
                // Upgrade the earlier combined lifecycle without inventing a cancellation request.
                sql.executeUpdate("""
                        UPDATE execution_reservation
                        SET status = CASE WHEN status = 'INVALIDATED' THEN 'RELEASED' ELSE 'APPLIED_UNCOMMITTED' END,
                            payload = payload || jsonb_build_object(
                                'status', CASE WHEN status = 'INVALIDATED' THEN 'RELEASED' ELSE 'APPLIED_UNCOMMITTED' END,
                                'cancellationStatus', 'NONE',
                                'compensation', jsonb_build_object(
                                    'status', CASE status WHEN 'COMPENSATION_REQUIRED' THEN 'REQUIRED'
                                                          WHEN 'COMPENSATING' THEN 'RUNNING'
                                                          WHEN 'COMPENSATED' THEN 'COMPENSATED' ELSE 'NONE' END,
                                    'attemptId', CASE WHEN status IN ('COMPENSATING','COMPENSATED') THEN reservation_id END,
                                    'fencingToken', CASE WHEN status IN ('COMPENSATING','COMPENSATED') THEN fencing_token ELSE 0 END,
                                    'expiresAt', CASE WHEN status IN ('COMPENSATING','COMPENSATED') THEN payload->'expiresAt' END))
                        WHERE status IN ('INVALIDATED','COMPENSATION_REQUIRED','COMPENSATING','COMPENSATED')
                        """);
                boolean hasEvents;
                boolean hasStreams;
                try (var tables = sql.executeQuery("""
                        SELECT to_regclass('agent_event') IS NOT NULL, to_regclass('agent_stream') IS NOT NULL
                        """)) {
                    tables.next();
                    hasEvents = tables.getBoolean(1);
                    hasStreams = tables.getBoolean(2);
                }
                if (hasEvents && hasStreams) {
                    DecisionProjection.install(connection);
                    return;
                }
                sql.executeUpdate(CREATE_EVENT);
                sql.executeUpdate(CREATE_STREAM);
                if (!hasEvents) {
                    migratePreviousTable(connection);
                }
                try (var gaps = sql.executeQuery("""
                        SELECT task_id FROM agent_event GROUP BY task_id HAVING count(*) <> max(sequence) LIMIT 1
                        """)) {
                    if (gaps.next()) {
                        throw new SQLException("Cannot migrate incomplete stream " + gaps.getObject(1));
                    }
                }
                sql.executeUpdate("""
                        INSERT INTO agent_stream(task_id, version)
                        SELECT task_id, max(sequence) FROM agent_event GROUP BY task_id
                        """);
                DecisionProjection.install(connection);
            }
        });
    }

    private static void migratePreviousTable(Connection connection) throws SQLException {
        try (var sql = connection.createStatement()) {
            boolean usesTextIds;
            try (var rows = sql.executeQuery("""
                    SELECT atttypid = 'text'::regtype FROM pg_attribute
                    WHERE attrelid = to_regclass('agent_events') AND attname = 'task_id' AND NOT attisdropped
                    """)) {
                if (!rows.next()) {
                    return;
                }
                usesTextIds = rows.getBoolean(1);
            }
            if (usesTextIds) {
                sql.executeUpdate("ALTER TABLE agent_events RENAME TO agent_events_legacy");
                copyLegacyEvents(connection);
            } else {
                sql.executeUpdate("ALTER TABLE agent_events RENAME TO agent_events_uuid_legacy");
                sql.executeUpdate("""
                        INSERT INTO agent_event(event_id, task_id, sequence, event_type, schema_version, occurred_at, payload)
                        SELECT event_id, task_id, sequence, event_type, schema_version, occurred_at, payload
                        FROM agent_events_uuid_legacy
                        """);
            }
        }
    }

    private static void copyLegacyEvents(Connection connection) throws SQLException {
        String select = """
                SELECT task_id, event_id, event_type, payload->>'action' AS action, payload->>'status' AS status
                FROM agent_events_legacy ORDER BY task_id, sequence
                """;
        String insert = """
                INSERT INTO agent_event(task_id, sequence, event_id, event_type, schema_version, occurred_at, payload)
                SELECT ?, sequence, event_id, ?, 1, occurred_at, payload
                FROM agent_events_legacy WHERE event_id = ?
                """;
        try (var query = connection.createStatement(); var write = connection.prepareStatement(insert)) {
            query.setFetchSize(256);
            var seen = new HashSet<UUID>();
            String previous = null;
            UUID task = null;
            try (var rows = query.executeQuery(select)) {
                while (rows.next()) {
                    String name = rows.getString("task_id");
                    if (!name.equals(previous)) {
                        task = TaskIds.from(name);
                        if (!seen.add(task)) {
                            throw new SQLException("Multiple legacy task names map to " + task);
                        }
                        previous = name;
                    }
                    EventType type = switch (rows.getString("event_type")) {
                        case "ACTION_SCHEDULED" -> Action.valueOf(rows.getString("action")).started();
                        case "AGENT_EXECUTED" -> {
                            var action = Action.valueOf(rows.getString("action"));
                            var status = TaskStatus.valueOf(rows.getString("status"));
                            yield action.result(status == TaskStatus.RUNNING && action != Action.TEST
                                    ? action.target() : status);
                        }
                        default -> EventType.valueOf(rows.getString("event_type"));
                    };
                    write.setObject(1, task);
                    write.setString(2, type.name());
                    write.setObject(3, rows.getObject("event_id", UUID.class));
                    write.executeUpdate();
                }
            }
        }
    }
}
