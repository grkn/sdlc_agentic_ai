package recovery;

import java.util.List;
import java.util.UUID;
import java.util.Optional;
import java.util.Map;
import java.util.Set;
import static recovery.planning.SemanticStrategySimilarity.*;

public interface RecoveryStore {
    default void indexStrategies(UUID project, Set<String> strategies) { }

    default Map<String,Double> similarities(UUID project, String query, Set<String> candidates) {
        var vector = embed(query);
        var scores = new java.util.HashMap<String,Double>();
        for (var text : candidates) scores.put(text, cosine(vector,embed(text)));
        return Map.copyOf(scores);
    }

    List<Journal.Entry> history(UUID project);
    Optional<UUID> projectOf(UUID task);
    void commit(UUID project, long expectedRevision, List<Journal.Entry> changes);
}
