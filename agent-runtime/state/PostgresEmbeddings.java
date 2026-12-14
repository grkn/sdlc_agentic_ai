package state;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import recovery.planning.StrategyVectorStore;
import java.util.*;
import static recovery.planning.SemanticStrategySimilarity.*;

/** A rebuildable, project-scoped embedding cache. The event journal remains the source of truth. */
public final class PostgresEmbeddings implements StrategyVectorStore {
    private final Connection db;

    /** The caller owns this connection. Apply scripts/strategy-embeddings.sql before first use. */
    public PostgresEmbeddings(Connection db) {
        this.db = Objects.requireNonNull(db);
    }

    @Override
    public synchronized void index(UUID project, Set<String> strategies) {
        try { insertMissing(project, strategies); }
        catch (SQLException e) { throw new IllegalStateException("Cannot index strategies in pgvector", e); }
    }

    @Override
    public synchronized Map<String, Double> scores(UUID project, String query, Set<String> candidates) {
        if (candidates.isEmpty()) return Map.of();
        try { return compareVectors(project, query, candidates); }
        catch (SQLException e) { throw new IllegalStateException("Cannot compare strategies in pgvector", e); }
    }

    private static String key(String text) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical(text).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private void insertMissing(UUID project, Set<String> strategies) throws SQLException {
        var missing = new LinkedHashMap<String, String>();
        for (var text : strategies) missing.put(key(text), text);
        if (missing.isEmpty()) return;
        try (var q = db.prepareStatement("""
                SELECT content_hash FROM strategy_embedding
                WHERE project_id=? AND model_id=? AND content_hash=ANY(?)
                """)) {
            q.setObject(1,project);
            q.setString(2,MODEL);
            q.setArray(3,db.createArrayOf("text",missing.keySet().toArray()));
            try (var rows = q.executeQuery()) {
                while (rows.next()) missing.remove(rows.getString(1));
            }
        }
        if (missing.isEmpty()) return;
        try (var q = db.prepareStatement("""
                INSERT INTO strategy_embedding(project_id,model_id,content_hash,embedding)
                VALUES (?,?,?,?::vector) ON CONFLICT (project_id,model_id,content_hash) DO NOTHING
                """)) {
            for (var entry : missing.entrySet()) {
                var vector = embed(entry.getValue());
                q.setObject(1,project);
                q.setString(2,MODEL);
                q.setString(3,entry.getKey());
                q.setString(4, Arrays.toString(vector));
                q.addBatch();
            }
            q.executeBatch();
        }
    }

    private Map<String,Double> compareVectors(UUID project, String query, Set<String> candidates) throws SQLException {
        var texts = new HashSet<>(candidates);
        texts.add(query);
        insertMissing(project,texts);
        try (var q = db.prepareStatement("""
                SELECT b.content_hash, 1 - (a.embedding <=> b.embedding)
                FROM strategy_embedding a JOIN strategy_embedding b USING (project_id,model_id)
                WHERE a.project_id=? AND a.model_id=? AND a.content_hash=? AND b.content_hash=ANY(?)
                """)) {
            q.setObject(1,project);
            q.setString(2,MODEL);
            q.setString(3,key(query));
            q.setArray(4,db.createArrayOf("text",candidates.stream().map(PostgresEmbeddings::key).toArray()));
            var results = new HashMap<String,Double>();
            try (var rows = q.executeQuery()) {
                while (rows.next()) results.put(rows.getString(1),rows.getDouble(2));
            }
            var scores = new HashMap<String,Double>();
            for (var candidate : candidates) scores.put(candidate,results.get(key(candidate)));
            return Map.copyOf(scores);
        }
    }
}
