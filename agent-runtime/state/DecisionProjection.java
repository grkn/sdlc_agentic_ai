package state;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** The accepting vote and its dependency rows share the stream transaction. */
final class DecisionProjection {
    private DecisionProjection() {}

    // A counter-proposal may inherit the last declared snapshot.
    private static final String PROJECT = """
            INSERT INTO decision_dependency
                (task_id, decision_id, dependency_id, dependency_type, expected_version, content_hash)
            SELECT a.task_id, (a.payload #>> '{message,decisionId}')::uuid, dep->>'resourceId',
                   coalesce(snapshot.types ->> (dep->>'resourceId'),
                            CASE WHEN dep->>'resourceId' LIKE 'decision:%' THEN 'HARD' ELSE 'DATA' END),
                   (dep->>'version')::bigint, dep->>'contentHash'
            FROM agent_event a
            CROSS JOIN LATERAL (
                SELECT p.payload #> '{decisionSnapshot,dependencies}' AS deps, p.payload->'dependencyTypes' AS types
                FROM agent_event p
                WHERE p.task_id = a.task_id AND p.sequence <= a.sequence
                  AND p.event_type = 'NEGOTIATION_MESSAGE'
                  AND p.payload->>'negotiationId' = a.payload->>'negotiationId'
                  AND jsonb_typeof(p.payload->'decisionSnapshot') = 'object'
                ORDER BY p.sequence DESC LIMIT 1
            ) snapshot
            CROSS JOIN LATERAL jsonb_array_elements(snapshot.deps) AS dep
            WHERE a.event_type = 'NEGOTIATION_MESSAGE' AND a.payload->>'status' = 'ACCEPTED'
            """;

    static void install(Connection connection) throws SQLException {
        try (var sql = connection.createStatement()) {
            try (var rows = sql.executeQuery("SELECT to_regclass('decision_dependency') IS NOT NULL")) {
                rows.next();
                if (rows.getBoolean(1)) {
                    return;
                }
            }
            sql.executeUpdate("""
                    CREATE TABLE decision_dependency (
                        task_id UUID NOT NULL,
                        decision_id UUID NOT NULL,
                        dependency_id VARCHAR(255) NOT NULL,
                        dependency_type VARCHAR(30) NOT NULL,
                        expected_version BIGINT NOT NULL,
                        content_hash VARCHAR(128),
                        PRIMARY KEY (task_id, decision_id, dependency_id)
                    )
                    """);
            sql.executeUpdate("CREATE INDEX idx_dependency_id ON decision_dependency(dependency_id, task_id)");
            sql.executeUpdate(PROJECT);
        }
    }

    static void append(Connection connection, UUID eventId) throws SQLException {
        try (var sql = connection.prepareStatement(PROJECT + " AND a.event_id = ?")) {
            sql.setObject(1, eventId);
            sql.executeUpdate();
        }
    }

    static Set<UUID> affected(Connection connection, UUID taskId, String resourceId) throws SQLException {
        // UNION deduplicates the decision IDs across recursion levels, including cycles.
        try (var sql = connection.prepareStatement("""
                WITH RECURSIVE affected(decision_id) AS (
                    SELECT decision_id FROM decision_dependency WHERE task_id = ? AND dependency_id = ?
                    UNION
                    SELECT d.decision_id FROM decision_dependency d
                    JOIN affected a ON d.dependency_id = 'decision:' || a.decision_id::text
                    WHERE d.task_id = ?
                )
                SELECT decision_id FROM affected
                """)) {
            sql.setObject(1, taskId);
            sql.setString(2, resourceId);
            sql.setObject(3, taskId);
            var affected = new HashSet<UUID>();
            try (var rows = sql.executeQuery()) {
                while (rows.next()) {
                    affected.add(rows.getObject(1, UUID.class));
                }
            }
            return Set.copyOf(affected);
        }
    }
}
