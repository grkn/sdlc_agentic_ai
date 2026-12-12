package state;

import recovery.Journal;
import java.sql.*;
import java.util.*;

final class PostgresRecovery {
    static void install(Statement sql) throws SQLException {
        sql.executeUpdate("""
                CREATE TABLE IF NOT EXISTS recovery_event (
                  position BIGSERIAL PRIMARY KEY, project_id UUID NOT NULL, subject UUID NOT NULL,
                  sequence BIGINT NOT NULL CHECK(sequence > 0), kind TEXT NOT NULL, payload JSONB NOT NULL,
                  UNIQUE(project_id, subject, sequence))
                """);
        sql.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS task_owner ON recovery_event(subject) WHERE kind='TASK_ATTACHED'");
        sql.executeUpdate("CREATE INDEX IF NOT EXISTS recovery_history ON recovery_event(project_id,position)");
    }

    static void lock(Connection c, UUID id, boolean shared) throws SQLException {
        String fn = shared ? "pg_advisory_xact_lock_shared" : "pg_advisory_xact_lock";
        try (var q = c.prepareStatement("SELECT " + fn + "(?)")) {
            q.setLong(1, id.getMostSignificantBits() ^ id.getLeastSignificantBits());
            q.execute();
        }
    }

    static Optional<UUID> owner(Connection c, UUID task) throws SQLException {
        try (var q = c.prepareStatement("SELECT project_id FROM recovery_event WHERE subject=? AND kind='TASK_ATTACHED'")) {
            q.setObject(1, task);
            try (var r = q.executeQuery()) {
                return r.next() ? Optional.of(r.getObject(1, UUID.class)) : Optional.empty();
            }
        }
    }

    static List<Journal.Entry> read(Connection c, UUID project) throws SQLException {
        var events = new ArrayList<Journal.Entry>();
        try (var q = c.prepareStatement("SELECT payload FROM recovery_event WHERE project_id=? ORDER BY position")) {
            q.setObject(1, project);
            try (var r = q.executeQuery()) {
                while (r.next()) events.add(Journal.JSON.readValue(r.getString(1), Journal.Entry.class));
            } catch (java.io.IOException e) { throw new SQLException(e); }
        }
        return List.copyOf(events);
    }

    static void commit(Connection c, UUID project, long version, List<Journal.Entry> changes) throws SQLException {
        JdbcTransaction.run(c, () -> {
            for (var e : changes) if (e.type().equals("TASK_ATTACHED")) lock(c, e.subject(), false);
            lock(c, project, false);
            try (var q = c.prepareStatement("SELECT count(*) FROM recovery_event WHERE project_id=?")) {
                q.setObject(1, project);
                try (var r = q.executeQuery()) {
                    r.next();
                    if (r.getLong(1) != version) throw new ConcurrencyConflictException(project, version);
                }
            }
            try (var q = c.prepareStatement("""
                    INSERT INTO recovery_event(project_id,subject,sequence,kind,payload)
                    VALUES (?,?,?,?,CAST(? AS jsonb))
                    """)) {
                for (var e : changes) {
                    q.setObject(1, project);
                    q.setObject(2, e.subject());
                    q.setLong(3, e.sequence());
                    q.setString(4, e.type());
                    q.setString(5, Journal.JSON.valueToTree(e).toString());
                    q.addBatch();
                }
                q.executeBatch();
            }
        });
    }
}
