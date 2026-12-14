package reasoning.generation;

import reasoning.integration.LlmProviderPort;
import reasoning.integration.LlmProviderPort.*;
import reasoning.domain.ReasoningCandidate.Draft;

public final class CandidateExpander {
    private CandidateExpander() {}
    public static Metered<Draft> expand(LlmProviderPort provider, Request request) {
        if (request.parents().size() != 1)
            throw new IllegalArgumentException("Invalid expand inputs");
        return provider.generate(request);
    }
}
