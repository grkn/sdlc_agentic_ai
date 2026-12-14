package reasoning.orchestration;

import classifier.FailureClassifier;
import context.ContextManager;
import reasoning.domain.*;
import reasoning.domain.ReasoningSession.*;
import reasoning.evaluation.RankingEngine;
import reasoning.integration.*;
import reasoning.persistence.*;
import recovery.*;
import state.ConcurrencyConflictException;
import java.util.*;
import java.util.function.BiConsumer;
import static reasoning.domain.SearchResult.Termination.*;

/** One externally metered operation per step. Replay is a pure projection read. */
public final class ReasoningEngine {
    private final RecoveryCoordinator control;
    private final ReasoningServices services;
    private final PolicyEnginePort policy;
    private final SearchController controller;

    public ReasoningEngine(RecoveryCoordinator control, ReasoningServices services, PolicyEnginePort policy,
                           FailureClassifier classifier) {
        this.control = control;
        this.services = services;
        this.policy = policy;
        this.controller = new SearchController(services,policy,classifier);
    }

    public SearchState start(UUID id, UUID task, Requirements requirements, Set<String> inputs,
                             ReasoningBudget budget, Settings settings) {
        return initialize(id,task,requirements,inputs,budget,settings,null);
    }

    /** Reuse immutable content under a new authorization. Never copy an old score or ruling. */
    public SearchState reconsider(UUID id, Origin origin, Requirements requirements, Set<String> inputs,
                                  ReasoningBudget budget, Settings settings) {
        var task = replay(origin.sessionId()).session.context().snapshot().taskId();
        return initialize(id,task,requirements,inputs,budget,settings,origin);
    }

    private SearchState initialize(UUID id, UUID task, Requirements requirements, Set<String> inputs,
                                   ReasoningBudget budget, Settings settings, Origin origin) {
        if (!services.policyVersion().equals(settings.policyVersion())) throw new IllegalArgumentException("Policy changed");
        var strategy = services.strategies().select(settings,budget,services.simulator() != null);
        return control.write(id,j -> {
            var context = policy.contexts().capture(task,requirements,inputs,j.now());
            var s = new SearchState();
            s.session = new ReasoningSession(id,context,budget,settings,strategy.name(),
                    ContextManager.hash(List.of(strategy.name(),settings.model(),settings.exploration(),
                            budget.branching(),budget.beamWidth())),j.now(),origin);
            new ReasoningSessionRepository(j).create(s.session);
            if (origin == null) FrontierManager.initialize(s,strategy);
            else {
                var source = new SearchStateRepository(j).load(origin.sessionId());
                if (!source.closed) throw new IllegalArgumentException("Finish the previous search first");
                var draft = source.node(origin.candidateId()).candidate.draft();
                var operation = ReasoningCandidate.Operation.REVALIDATE;
                s.current = UUID.randomUUID();
                s.work = new SearchState.Work(operation,List.of(),0,0);
                s.iteration = 1;
                s.nodes.add(new ReasoningNode(new ReasoningCandidate(s.current,id,List.of(),draft,
                        services.duplicates().fingerprint(s.session,draft),context.snapshot().contextId(),
                        strategy.name(),0,operation,j.now())));
            }
            new SearchStateRepository(j).save(s,"SEARCH_INITIALIZED");
            return s;
        });
    }

    public SearchState replay(UUID id) { return new SearchStateRepository(control.read()).load(id); }
    public List<ReasoningHistory> history(UUID id) { return new ReasoningHistoryRepository(control.read()).load(id); }

    private SearchState update(UUID id, String event, BiConsumer<Journal,SearchState> change) {
        for (int retry=0; ; retry++) {
            try {
                return control.write(id,j -> {
                    var repository = new SearchStateRepository(j);
                    var state = repository.load(id);
                    change.accept(j,state);
                    repository.save(state,event);
                    return state;
                });
            } catch (ConcurrencyConflictException conflict) {
                if (retry >= 4) throw conflict;
            }
        }
    }

    public SearchState step(UUID id) {
        var state = update(id,"SEARCH_OPERATION_CLAIMED",controller::claim);
        if (state.closed) return state;
        var claim = state.reserved;
        var receipt = controller.invoke(state);
        return update(id,"SEARCH_OPERATION_RECONCILED",(j,s) -> controller.reconcile(j,s,claim,receipt));
    }

    /** A lost result must be investigated before explicitly retiring its claim. Never resend it. */
    public SearchState abandon(UUID id, UUID reservation, String evidence) {
        if (evidence.isBlank()) throw new IllegalArgumentException("Reconciliation evidence required");
        return update(id,"SEARCH_OPERATION_UNCERTAIN",(j,s) -> {
            if (s.reserved == null || !s.reserved.id().equals(reservation))
                throw new IllegalStateException("Stale reservation");
            reasoning.optimization.BudgetManager.reconcile(s,reservation,s.reserved.ceiling());
            s.detail = evidence;
            s.termination = ESCALATED;
            s.closed = true;
        });
    }

    public SearchState cancel(UUID id) {
        return update(id,"SEARCH_CANCELLED",(j,s) -> {
            if (s.closed || (s.reserved != null && s.reserved.phase() == SearchState.Phase.SUBMISSION))
                throw new IllegalStateException("Submission or session already committed");
            s.cancelled = true;
            if (s.reserved == null) {
                s.termination = CANCELLED;
                s.closed = true;
            }
        });
    }

    public SearchResult run(UUID id) {
        var state = replay(id);
        while (!state.closed) state = step(id);
        return result(state);
    }

    public SearchResult result(UUID id) { return result(replay(id)); }

    private SearchResult result(SearchState s) {
        if (!s.closed) throw new IllegalStateException("Search incomplete");
        var selected = s.best == null || s.decision == null ? null : s.node(s.best);
        return new SearchResult(s.session,selected,RankingEngine.rank(s).stream().filter(n -> n != selected).toList(),
                s.nodes.stream().filter(n -> n.lifecycle.contains(ReasoningStatus.REJECTED)).toList(),
                List.copyOf(s.nodes),s.consumed,s.remaining(),s.termination,s.decision);
    }
}
