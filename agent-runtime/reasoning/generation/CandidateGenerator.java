package reasoning.generation;

import reasoning.domain.*;
import reasoning.integration.LlmProviderPort;
import reasoning.integration.LlmProviderPort.*;
import reasoning.domain.ReasoningCandidate.Draft;

public record CandidateGenerator(LlmProviderPort provider) {
    public Metered<Draft> generate(SearchState state) {
        var parents = state.work.parents().stream().map(state::node)
                .map(n -> new Parent(n.candidate, n.evaluation, n.reason)).toList();
        var request = new Request(state.session, state.work, parents, state.reserved);
        return switch (state.work.operation()) {
            case GENERATE -> {
                if (!parents.isEmpty()) throw new IllegalArgumentException("Root has parents");
                yield provider.generate(request);
            }
            case EXPAND -> CandidateExpander.expand(provider, request);
            case REPAIR -> CandidateRepair.repair(provider, request);
            case MERGE -> CandidateMerger.merge(provider, request);
            case REVALIDATE -> throw new IllegalStateException("Revalidation uses an existing artifact");
        };
    }
}
