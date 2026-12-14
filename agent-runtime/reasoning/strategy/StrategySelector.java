package reasoning.strategy;

import java.util.*;
import reasoning.domain.ReasoningBudget;
import reasoning.domain.ReasoningSession.Settings;

/** Register versioned strategies and override automatic selection without changing the search loop. */
public class StrategySelector {
    private final Map<String,SearchStrategy> strategies = new LinkedHashMap<>();
    public StrategySelector() {
        register(new SequentialReasoning());
        register(new TreeOfThoughts());
        register(new GraphOfThoughts());
        register(new BeamSearch(new TreeOfThoughts()));
        register(new MonteCarloTreeSearch());
    }
    public void register(SearchStrategy strategy) {
        if (strategies.putIfAbsent(strategy.name(), strategy) != null) throw new IllegalArgumentException("Duplicate strategy");
    }
    public SearchStrategy get(String name) { return Objects.requireNonNull(strategies.get(name), "Unknown strategy " + name); }

    public SearchStrategy select(Settings settings, ReasoningBudget budget, boolean simulator) {
        var p = settings.problem();
        boolean canSimulate = simulator && p.reliableEvaluation() && settings.simulation().toolCalls() > 0;
        if (!settings.strategy().equals("AUTO")) {
            var configured = get(settings.strategy());
            if (configured.simulates() && !canSimulate) throw new IllegalArgumentException("Reliable simulation required");
            return configured;
        }
        if (budget.iterations() < 2 || budget.limit().llmCalls() < 2 || budget.branching() == 1)
            return get("SEQUENTIAL");
        var scores = new LinkedHashMap<String,Double>();
        scores.put("SEQUENTIAL", p.complex() ? 0.0 : 1-p.uncertainty());
        scores.put("TREE", p.complex() ? 0.6 : 0.25);
        if (p.composable()) scores.put("GRAPH", 0.9);
        if (budget.beamWidth() < budget.branching()) scores.put("BEAM_TREE", 0.75);
        if (canSimulate && budget.iterations() > budget.branching()) scores.put("MCTS", p.uncertainty());
        return get(Collections.max(scores.keySet(), Comparator.comparingDouble(k ->
                scores.get(k) + p.successRates().getOrDefault(k,0.0)*0.5)));
    }
}
