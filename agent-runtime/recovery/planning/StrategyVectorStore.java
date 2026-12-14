package recovery.planning;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Model-specific strategy index. Return one cosine score for each requested candidate. */
public interface StrategyVectorStore {
    void index(UUID project, Set<String> strategies);
    Map<String, Double> scores(UUID project, String query, Set<String> candidates);
}
