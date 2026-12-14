package state;

import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import recovery.planning.SemanticStrategySimilarity;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in with mvn -Dtest=PgVectorIT test. No host database credentials. */
class PgVectorIT {
    @Test void persistsAndComparesRealEmbeddingsAcrossConnections() throws Exception {
        try (var pg = new PostgreSQLContainer("pgvector/pgvector:pg18")) {
            pg.start();
            var project = UUID.randomUUID();
            var method = "Kafka + Saga";
            var similar = "Use the Saga pattern with Apache Kafka";
            var unrelated = "Generate a weekly weather report";
            try (var db = DriverManager.getConnection(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
                 var sql = db.createStatement()) {
                sql.execute(Files.readString(Path.of("scripts/strategy-embeddings.sql")));
                var store = new PostgreSqlEventStore(db);
                store.indexStrategies(project, Set.of(method, similar, unrelated));
                store.indexStrategies(project, Set.of("  KAFKA  +  saga "));
                store.indexStrategies(UUID.randomUUID(), Set.of(method));
                try (var rows = sql.executeQuery("""
                        SELECT count(*), count(DISTINCT project_id), min(vector_dims(embedding)),
                               min(pg_typeof(embedding)::text) FROM strategy_embedding
                        """)) {
                    assertTrue(rows.next());
                    assertEquals(4, rows.getInt(1));
                    assertEquals(2, rows.getInt(2));
                    assertEquals(384, rows.getInt(3));
                    assertEquals("vector",rows.getString(4));
                }
            }
            try (var db = DriverManager.getConnection(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword())) {
                var scores = new PostgreSqlEventStore(db).similarities(project, method, Set.of(method, similar, unrelated));
                assertEquals(1, scores.get(method), 0.00001);
                assertTrue(scores.get(similar) > scores.get(unrelated));
                assertEquals(SemanticStrategySimilarity.compare(method,similar).cosine(),scores.get(similar),0.00001);
            }
        }
    }
}
