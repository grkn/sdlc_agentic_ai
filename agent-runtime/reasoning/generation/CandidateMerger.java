package reasoning.generation;

import reasoning.integration.LlmProviderPort;
import reasoning.integration.LlmProviderPort.*;
import reasoning.domain.ReasoningCandidate.Draft;

public final class CandidateMerger {
    private CandidateMerger() {}
    public static Metered<Draft> merge(LlmProviderPort provider, Request request) {
        if (request.parents().stream().map(p -> p.candidate().id()).distinct().count() < 2)
            throw new IllegalArgumentException("Invalid merge inputs");
        return provider.generate(request);
    }
}
