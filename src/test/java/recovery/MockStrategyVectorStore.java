package recovery;

import recovery.planning.StrategyVectorStore;
import java.util.*;

/** Test-only scores. No native model, network call, or database extension. */
public final class MockStrategyVectorStore implements StrategyVectorStore {
    public record Query(UUID project, String strategy, Set<String> candidates) {}
    public final Map<UUID, Set<String>> indexed = new HashMap<>();
    public final List<Query> queries = new ArrayList<>();
    public double cosine;

    @Override
    public void index(UUID project, Set<String> strategies) {
        indexed.computeIfAbsent(project, k -> new HashSet<>()).addAll(strategies);
    }

    @Override
    public Map<String, Double> scores(UUID project, String query, Set<String> candidates) {
        queries.add(new Query(project, query, Set.copyOf(candidates)));
        var result = new HashMap<String, Double>();
        for (var candidate : candidates) result.put(candidate, cosine);
        return result;
    }
}
