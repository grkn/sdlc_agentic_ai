package reasoning.orchestration;

import classifier.FailureClassifier;
import reasoning.domain.*;
import reasoning.domain.ReasoningBudget.Usage;
import reasoning.domain.ReasoningCandidate.Draft;
import reasoning.domain.SearchState.*;
import reasoning.evaluation.*;
import reasoning.generation.CandidateGenerator;
import reasoning.integration.*;
import reasoning.integration.LlmProviderPort.Metered;
import reasoning.optimization.BudgetManager;
import reasoning.strategy.SearchStrategy;
import recovery.*;
import java.util.*;
import static reasoning.domain.ReasoningStatus.*;
import static reasoning.domain.SearchResult.Termination.*;
import static reasoning.domain.SearchState.Phase.*;

final class SearchController {
    private final ReasoningServices services;
    private final PolicyEnginePort policy;
    private final ReasoningFailureDetector detector;

    SearchController(ReasoningServices services, PolicyEnginePort policy, FailureClassifier classifier) {
        this.services = services;
        this.policy = policy;
        detector = new ReasoningFailureDetector(classifier);
    }

    private boolean fresh(SearchState s) {
        return services.policyVersion().equals(s.session.settings().policyVersion()) && policy.contexts().valid(s.session.context());
    }

    private boolean blocked(Journal j, SearchState s) {
        return !new Hierarchy(j).holds(s.session.context().snapshot().taskId()).isEmpty();
    }

    private void close(SearchState s, SearchResult.Termination reason) {
        s.termination = reason;
        s.closed = true;
        if (reason == STALE_CONTEXT) {
            s.nodes.forEach(n -> n.move(STALE,"Context or policy changed"));
            s.best = null;
        }
    }

    private void finish(SearchState s, SearchResult.Termination reason) {
        if (s.best == null || reason == CANCELLED || reason == STALE_CONTEXT || reason == ESCALATED) {
            close(s,reason);
            return;
        }
        s.termination = reason;
        s.node(s.best).move(SELECTED,"Highest verified utility");
        BudgetManager.reserve(s,SUBMISSION,Usage.ZERO);
    }

    void claim(Journal j, SearchState s) {
        if (s.closed || s.reserved != null) throw new IllegalStateException("Session closed or busy");
        if (!fresh(s)) { close(s,STALE_CONTEXT); return; }
        if (blocked(j,s)) { close(s,ESCALATED); return; }
        var stop = TerminationController.check(s,j.now());
        if (stop == TIME_LIMIT_REACHED && s.current != null && s.node(s.current).eligible()) {
            complete(j,s,services.strategies().get(s.session.strategy()),s.node(s.current),null,null);
        }
        if (stop != null) { finish(s,stop); return; }
        var strategy = services.strategies().get(s.session.strategy());
        var config = s.session.settings();
        if (s.work == null) {
            if (!BudgetManager.reserve(s,GENERATION,config.generation())) { finish(s,BUDGET_EXHAUSTED); return; }
            s.before = s.consumed;
            s.work = FrontierManager.take(s,strategy);
            s.iteration++;
        } else {
            var phase = s.node(s.current).evaluation == null ? EVALUATION : SIMULATION;
            if (!BudgetManager.reserve(s,phase,phase == EVALUATION ? config.evaluation() : config.simulation())) {
                // A missing rollout cannot erase verified evidence that was already paid for.
                if (phase == SIMULATION) complete(j,s,strategy,s.node(s.current),null,null);
                finish(s,BUDGET_EXHAUSTED);
                return;
            }
            if (phase == EVALUATION) s.node(s.current).move(VALIDATING,"Checking mandatory constraints");
        }
    }

    record Receipt(Object result, Usage usage, String error) {}

    /** The only adapter calls. Never run from replay, optimistic retries or a DB transaction. */
    Receipt invoke(SearchState s) {
        var claim = s.reserved;
        try {
            Metered<?> result = switch (claim.phase()) {
                case GENERATION -> new CandidateGenerator(services.provider()).generate(s);
                case EVALUATION -> evaluate(s);
                case SIMULATION -> services.simulator().simulate(s.session,s.node(s.current).candidate,claim);
                case SUBMISSION -> new Metered<>(policy.submit(s.session,s.node(s.best)),Usage.ZERO);
            };
            if ((claim.phase() == GENERATION && result.used().llmCalls() < 1) ||
                    (claim.phase() == SIMULATION && result.used().toolCalls() < 1))
                return new Receipt(null,claim.ceiling(),"Missing provider usage");
            return new Receipt(result.value(),result.used(),null);
        } catch (RuntimeException failure) {
            return new Receipt(null,claim.ceiling(),failure.getClass().getName());
        }
    }

    private record Assessment(EvaluationResult result, classifier.FailureContext diagnostic) {}

    private Metered<Assessment> evaluate(SearchState s) {
        var n = s.node(s.current);
        var local = Map.copyOf(services.validator().validate(s.session,n.candidate));
        boolean failed = local.values().stream().anyMatch(c -> c.verdict() == EvaluationResult.Verdict.FAIL);
        var collected = failed ? new Metered<>(new EvidenceCollector.Report(Map.of(),Map.of(),List.of()),Usage.ZERO)
                : services.collector().collect(s.session,n.candidate,s.reserved);
        if (!failed && collected.used().toolCalls() == 0) throw new IllegalArgumentException("Missing tool usage");
        var evaluation = CandidateEvaluator.evaluate(s.session,n.candidate,local,collected.value(),java.time.Instant.now());
        return new Metered<>(new Assessment(evaluation,collected.value().diagnostic()),collected.used());
    }

    void reconcile(Journal j, SearchState s, Reservation claim, Receipt receipt) {
        BudgetManager.reconcile(s,claim.id(),receipt.usage());
        if (s.closed) return;
        if (!fresh(s)) { close(s,STALE_CONTEXT); return; }
        if (s.cancelled || blocked(j,s)) { close(s,s.cancelled ? CANCELLED : ESCALATED); return; }
        if (claim.phase() == SUBMISSION) {
            if (receipt.error() != null) {
                s.detail = receipt.error();
                close(s,ESCALATED);
            } else {
                var submission = (PolicyEnginePort.Submission)receipt.result();
                s.decision = submission.outcome();
                if (submission.submitted()) s.node(s.best).move(PROPOSED,s.decision.name());
                else s.detail = "Policy or sender permission blocked submission";
                if (s.decision == DecisionAuthorityPort.Decision.ESCALATE) s.termination = ESCALATED;
                s.closed = true;
            }
            return;
        }
        var strategy = services.strategies().get(s.session.strategy());
        if (receipt.error() != null) {
            var n = s.current == null ? null : s.node(s.current);
            if (n != null) n.move(PENDING_VERIFICATION,receipt.error());
            complete(j,s,strategy,n,receipt.error(),null);
            return;
        }
        switch (claim.phase()) {
            case GENERATION -> generated(j,s,strategy,(Draft)receipt.result());
            case EVALUATION -> {
                var node = s.node(s.current);
                var assessment = (Assessment)receipt.result();
                CandidateEvaluator.apply(node,assessment.result());
                if (node.eligible() && strategy.simulates()) return;
                complete(j,s,strategy,node,null,assessment.diagnostic());
            }
            case SIMULATION -> {
                var node = s.node(s.current);
                var simulation = (RewardFunction.Simulation)receipt.result();
                node.simulation = simulation.reward();
                node.simulationReference = simulation.reference();
                complete(j,s,strategy,node,null,null);
            }
            default -> throw new IllegalStateException("Unexpected receipt");
        }
    }

    private void generated(Journal j, SearchState s, SearchStrategy strategy, Draft draft) {
        var candidate = new ReasoningCandidate(UUID.randomUUID(),s.session.id(),s.work.parents(),draft,
                services.duplicates().fingerprint(s.session,draft),s.session.context().snapshot().contextId(),
                s.session.strategy(),s.work.depth(),s.work.operation(),j.now());
        var n = new ReasoningNode(candidate);
        s.nodes.add(n);
        s.current = n.id();
        n.similar = services.duplicates().similar(s,n);
        services.duplicates().prior(s,n).ifPresent(old -> {
            n.duplicateOf = old.id();
            var e = old.evaluation;
            n.evaluation = new EvaluationResult(UUID.randomUUID(),n.id(),candidate.snapshotId(),e.evaluationVersion(),
                    e.weightVersion(),e.constraints(),e.metrics(),e.evidence(),e.utility(),e.status(),e.evaluatedAt());
            n.move(PRUNED,"Duplicate of " + old.id());
            complete(j,s,strategy,n,null,null);
        });
    }

    private void complete(Journal j, SearchState s, SearchStrategy strategy, ReasoningNode n, String error,
                          classifier.FailureContext diagnostic) {
        if (n != null) {
            strategy.feedback(s,n,n.simulation == null ? 0 : n.simulation);
            if (n.eligible()) n.move(RANKED,"Ranked by verified utility");
        }
        var ranked = RankingEngine.rank(s);
        s.best = ranked.isEmpty() ? null : ranked.getFirst().id();
        double high = ranked.isEmpty() ? 0 : ranked.getFirst().utility();
        double gain = high - s.highWater;
        s.stagnant = gain > 0 && gain >= s.session.settings().minImprovement() ? 0 : s.stagnant+1;
        s.highWater = Math.max(high,s.highWater);
        detector.observe(j,s,n,n != null && n.similar,error,diagnostic);
        FrontierManager.update(s,strategy,n);
        s.work = null;
        s.current = null;
        s.termination = TerminationController.check(s,j.now());
        if (s.termination != null && (s.best == null || s.termination == ESCALATED)) close(s,s.termination);
    }
}
