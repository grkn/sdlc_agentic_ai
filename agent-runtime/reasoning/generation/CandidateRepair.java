package reasoning.generation;

import reasoning.integration.LlmProviderPort;
import reasoning.integration.LlmProviderPort.*;
import reasoning.domain.ReasoningCandidate.Draft;

public final class CandidateRepair {
    private CandidateRepair() {}
    public static Metered<Draft> repair(LlmProviderPort provider, Request request) {
        if (request.parents().size() != 1 || request.parents().getFirst().feedback().isBlank())
            throw new IllegalArgumentException("Invalid repair inputs");
        return provider.generate(request);
    }
}
