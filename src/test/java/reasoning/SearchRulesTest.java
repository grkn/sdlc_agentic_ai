package reasoning;

import org.junit.jupiter.api.Test;
import reasoning.domain.*;
import reasoning.domain.ReasoningBudget.Usage;
import reasoning.domain.ReasoningSession.*;
import reasoning.evaluation.*;
import reasoning.optimization.BudgetManager;
import reasoning.orchestration.TerminationController;
import reasoning.strategy.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static reasoning.domain.EvaluationResult.*;

class SearchRulesTest {
    final Usage generate = new Usage(20,10,100,1,0);
    final Usage verify = new Usage(0,0,10,0,1);
    final ReasoningBudget budget = new ReasoningBudget(new Usage(100,50,500,5,5),3,5,2,2,Duration.ofMinutes(2));

    Settings settings(Problem problem) {
        return new Settings("AUTO","local","p1","e1","w2",Map.of("speed",.75,"quality",.25),
                true,1,.01,1,3,generate,verify,verify,problem);
    }

    SearchState state() {
        var s = new SearchState();
        var context = new Context("test",UUID.randomUUID(),null,
                new Requirements(List.of(),List.of(),Set.of(),List.of(),Set.of(),"c1"),Map.of(),"v1");
        s.session = new ReasoningSession(UUID.randomUUID(),context,budget,
                settings(new Problem(true,false,.8,true,false,Map.of())),"TREE","tree",Instant.EPOCH,null);
        return s;
    }

    @Test void automaticSelectionUsesCapabilitiesProblemAndSuccessHistory() {
        var selector = new StrategySelector();
        var problem = settings(new Problem(true,false,.9,true,false,Map.of()));
        assertEquals("TREE",selector.select(problem,budget,false).name());
        assertEquals("MCTS",selector.select(problem,budget,true).name());
        assertEquals("TREE",selector.select(settings(new Problem(true,false,.9,true,false,
                Map.of("TREE",1.0))),budget,true).name());
        assertEquals("GRAPH",selector.select(settings(new Problem(true,true,.5,false,false,Map.of())),budget,false).name());
        assertEquals("SEQUENTIAL",selector.select(settings(new Problem(false,false,.1,true,false,Map.of())),budget,true).name());
    }

    @Test void weightedRankingFiltersDominatedAlternativesButPreservesTradeoffs() {
        var s = state();
        for (var metrics : List.of(Map.of("speed",.8,"quality",.4),Map.of("speed",.6,"quality",.9),
                Map.of("speed",.5,"quality",.5))) {
            var candidate = new ReasoningCandidate(UUID.randomUUID(),s.session.id(),List.of(),null,"key",
                    UUID.randomUUID(),"TREE",0,ReasoningCandidate.Operation.GENERATE,Instant.EPOCH);
            var node = new ReasoningNode(candidate);
            CandidateEvaluator.apply(node,CandidateEvaluator.evaluate(s.session,candidate,Map.of(),
                    new EvidenceCollector.Report(Map.of(),metrics,List.of(new Evidence(Source.BENCHMARK,"benchmark"))),
                    Instant.EPOCH));
            s.nodes.add(node);
        }
        var ranked = RankingEngine.rank(s);
        assertEquals(2,ranked.size());
        assertEquals(.7,ranked.getFirst().utility(),1e-10);
        assertFalse(ranked.contains(s.nodes.getLast()));
    }

    @Test void reserveReconcileAndRejectStaleReceipts() {
        var s = state();
        assertTrue(BudgetManager.reserve(s,SearchState.Phase.GENERATION,generate));
        var id = s.reserved.id();
        assertThrows(IllegalStateException.class,() -> BudgetManager.reserve(s,SearchState.Phase.EVALUATION,verify));
        BudgetManager.reconcile(s,id,new Usage(5,2,10,1,0));
        assertEquals(490,s.remaining().micros());
        assertThrows(IllegalStateException.class,() -> BudgetManager.reconcile(s,id,generate));
        for (var usage : List.of(new Usage(96,0,0,0,0),new Usage(0,49,0,0,0),new Usage(0,0,491,0,0),
                new Usage(0,0,0,5,0),new Usage(0,0,0,0,6)))
            assertFalse(BudgetManager.reserve(s,SearchState.Phase.GENERATION,usage));
        assertEquals(SearchResult.Termination.TIME_LIMIT_REACHED,TerminationController.check(s,s.deadline()));
    }

    @Test void providerOverrunIsRecordedAndStopsAllFurtherWork() {
        var s = state();
        BudgetManager.reserve(s,SearchState.Phase.GENERATION,generate);
        BudgetManager.reconcile(s,s.reserved.id(),new Usage(5,1,550,1,0));
        assertTrue(s.closed);
        assertEquals(550,s.consumed.micros());
        assertEquals(Usage.ZERO,s.remaining());
        assertEquals(SearchResult.Termination.ESCALATED,s.termination);
    }
}
