package reasoning;

import domain.*;
import negotiation.NegotiationMessage;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import reasoning.domain.*;
import reasoning.domain.ReasoningBudget.Usage;
import reasoning.domain.ReasoningCandidate.*;
import reasoning.domain.ReasoningSession.*;
import reasoning.domain.EvaluationResult.*;
import reasoning.evaluation.*;
import reasoning.integration.*;
import reasoning.integration.DecisionAuthorityPort.Decision;
import reasoning.integration.LlmProviderPort.Metered;
import reasoning.optimization.*;
import reasoning.orchestration.*;
import reasoning.persistence.ReasoningNodeRepository;
import reasoning.strategy.*;
import recovery.Hierarchy;
import runtime.SdlcWorkflow;
import state.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static reasoning.domain.SearchResult.Termination.*;
import static reasoning.domain.ReasoningStatus.*;

class ReasoningEngineTest {
    final UUID project = UUID.randomUUID(), workflow = UUID.randomUUID(), task = TaskIds.from("total");
    final UUID id = UUID.randomUUID();
    final Usage generate = new Usage(20,10,100,1,0), verify = new Usage(0,0,20,0,1);
    final Requirements requirements = new Requirements(List.of("Calculate total"),List.of("Low latency"),
            Set.of("accuracy"),List.of("Readable"),Set.of(),"c1");
    final AtomicInteger calls = new AtomicInteger(), tests = new AtomicInteger(), submissions = new AtomicInteger();
    final StrategySelector strategies = new StrategySelector();
    DuplicateDetector detector = new DuplicateDetector();
    final Usage limit = new Usage(1000,1000,5000,50,50);
    ReasoningBudget budget = new ReasoningBudget(limit,2,10,2,2,Duration.ofMinutes(1));
    Problem problem = new Problem(true,false,0.8,true,false,Map.of());
    String strategy = "TREE";
    String policyVersion = "p1";
    Decision ruling = Decision.APPROVE;
    boolean permitted = true;
    double target = 1.0;
    EventStore store = new InMemoryEventStore();
    SdlcWorkflow flow;
    RewardFunction simulation;
    LlmProviderPort provider = request -> draft("a" + calls.incrementAndGet());
    ConstraintValidator validator = (s,c) -> Map.of("accuracy",check(Verdict.PASS,false));
    EvidenceCollector collector = (s,c,r) -> report(.4 + .02 * tests.incrementAndGet(),Source.UNIT_TEST);

    Metered<Draft> draft(String content) {
        return new Metered<>(new Draft("artifact/" + content,context.ContextManager.hash(content),
                Map.of("currency","USD"),"Sum both items"),new Usage(10,5,50,1,0));
    }

    Check check(Verdict verdict, boolean repairable) {
        return new Check(verdict,"Check both line items",List.of("check/1"),repairable);
    }

    Metered<EvidenceCollector.Report> report(double score, Source source) {
        return new Metered<>(new EvidenceCollector.Report(Map.of(),Map.of("accuracy",score),
                List.of(new Evidence(source,"test/1"))),verify);
    }

    void setup(EventStore db) {
        store = db;
        flow = new SdlcWorkflow(store);
        flow.create("total",90,10,false);
        var control = flow.recovery(project);
        control.write(project,j -> {
            var hierarchy = new Hierarchy(j);
            hierarchy.create(project, Hierarchy.Scope.PROJECT,null,"Store");
            hierarchy.create(workflow, Hierarchy.Scope.WORKFLOW,project,"Orders");
            return project;
        });
        control.attach(workflow,"total");
    }

    @BeforeEach void setup() { setup(store); }

    ReasoningEngine engine() {
        var authority = new DecisionAuthorityPort() {
            public boolean permits(Agent agent, NegotiationMessage message) { return permitted; }
            public Decision submit(Proposal proposal) {
                assertTrue(proposal.evaluation().feasible());
                assertEquals(proposal.candidate().id(),proposal.evaluation().candidateId());
                submissions.incrementAndGet();
                return ruling;
            }
        };
        return flow.reasoning(project,new ReasoningServices(provider,validator,collector,simulation,
                authority,policyVersion,strategies,detector));
    }

    Settings settings() {
        return new Settings(strategy,"test-model",policyVersion,"e1","w1",Map.of("accuracy",1.0),
                false,target,0,1.41,20,generate,verify,verify,problem);
    }

    ReasoningEngine start(UUID session) {
        var engine = engine();
        engine.start(session,task,requirements,Set.of("first","second"),budget,settings());
        return engine;
    }

    @Test void repairPreservesParentsAndDoesNotExecuteApprovedWork() {
        strategy = "SEQUENTIAL";
        target = .4;
        validator = (s,c) -> Map.of("accuracy",check(c.depth()==0 ? Verdict.FAIL : Verdict.PASS,true));
        var engine = start(id);
        var result = engine.run(id);
        assertEquals(SUCCESS,result.reason());
        assertEquals(Decision.APPROVE,result.decision());
        assertEquals(1,tests.get());
        assertEquals(2,calls.get());
        var rejected = result.rejected().getFirst();
        assertEquals(REJECTED,rejected.status);
        assertEquals(Operation.REPAIR,result.selected().candidate.operation());
        assertEquals(List.of(rejected.id()),result.selected().candidate.parents());
        assertEquals(List.of(GENERATED,VALIDATING,FEASIBLE,EVALUATED,RANKED,SELECTED,PROPOSED),
                result.selected().lifecycle);
        assertEquals(1,submissions.get());
        assertEquals(TaskStatus.CREATED,flow.load("total").agentState().status());
        assertEquals(2,engine.history(id).size());
        assertEquals(120,result.consumed().micros());
    }

    @Test void graphMergesIndependentAlternativesAndKeepsEvidence() {
        strategy = "GRAPH";
        budget = new ReasoningBudget(limit,1,3,2,2,Duration.ofMinutes(1));
        var result = start(id).run(id);
        assertEquals(Operation.MERGE,result.selected().candidate.operation());
        assertEquals(2,result.selected().candidate.parents().size());
        assertEquals(2,new ReasoningNodeRepository(flow.recovery(project).read())
                .ancestry(id,result.selected().id()).size());
        assertEquals(2,result.alternatives().size());
        assertEquals("test/1",result.selected().evaluation.evidence().getFirst().reference());
    }

    @Test void beamRetainsOnlyTopParentsPerLevel() {
        strategy = "BEAM_TREE";
        budget = new ReasoningBudget(limit,1,10,3,1,Duration.ofMinutes(1));
        var engine = start(id);
        for (int i=0;i<6;i++) engine.step(id);
        var s = engine.replay(id);
        assertEquals(1,s.frontier.size());
        assertTrue(s.frontier.stream().allMatch(w -> w.parents().equals(List.of(s.best))));
        assertEquals(2,s.nodes.stream().filter(n -> n.status == PRUNED).count());
        assertEquals(6,engine.run(id).graph().size());
    }

    @Test void similarArtifactsAreFlaggedBeforeEvaluationButCannotShareEvidence() {
        detector = DuplicateDetector.withEmbeddings(Map.of(
                context.ContextManager.hash("a1"),new float[]{1,0},
                context.ContextManager.hash("a2"),new float[]{1,.01f}),.9);
        var engine = start(id);
        engine.step(id);
        engine.step(id);
        var second = engine.step(id).nodes.getLast();
        assertTrue(second.similar);
        assertNull(second.duplicateOf);
        assertNull(second.evaluation);
        engine.step(id);
        assertEquals(2,tests.get());
        assertTrue(engine.history(id).getLast().similar());
    }

    @Test void duplicateDoesNotEvaluateTwiceAndNewSnapshotRechecks() {
        provider = request -> draft("same");
        budget = new ReasoningBudget(limit,0,5,2,2,Duration.ofMinutes(1));
        var engine = start(id);
        var result = engine.run(id);
        assertEquals(1,tests.get());
        assertEquals(result.selected().id(),engine.history(id).getLast().duplicateOf());
        new StateManager(store).updateResources(flow.load("total"),Map.of("first",80));
        var another = UUID.randomUUID();
        var changed = start(another).run(another);
        assertEquals(2,tests.get());
        assertNotEquals(result.session().context().fingerprint(),changed.session().context().fingerprint());
    }

    @Test void invalidHighScoreAndUnknownChecksAreNeverSelected() {
        collector = (s,c,r) -> new Metered<>(new EvidenceCollector.Report(Map.of("accuracy",
                check(c.draft().artifactReference().endsWith("1") ? Verdict.FAIL : Verdict.UNKNOWN,false)),
                Map.of("accuracy",1.0),List.of(new Evidence(Source.UNIT_TEST,"test"))),verify);
        validator = (s,c) -> Map.of();
        var result = start(id).run(id);
        assertEquals(1.0,result.rejected().getFirst().utility());
        assertNull(result.selected());
        assertEquals(0,submissions.get());
        assertEquals(ESCALATED,result.reason());
    }

    @Test void noFeasibleCandidateIsDifferentFromInsufficientBudget() {
        validator = (s,c) -> Map.of("accuracy",check(Verdict.FAIL,false));
        var result = start(id).run(id);
        assertEquals(NO_FEASIBLE_CANDIDATE,result.reason());
        assertEquals(0,tests.get());
        assertNull(result.selected());
    }

    @Test void semanticOrSimulatedScoresAloneCannotVerify() {
        collector = (s,c,r) -> report(1,c.draft().artifactReference().endsWith("1") ? Source.SEMANTIC : Source.SIMULATION);
        var result = start(id).run(id);
        assertNull(result.selected());
        assertTrue(result.graph().stream().allMatch(n -> n.status == PENDING_VERIFICATION));
    }

    @Test void criticalRequiresIndependentVerification() {
        problem = new Problem(true,false,1,true,true,Map.of());
        assertNull(start(id).run(id).selected());
        collector = (s,c,r) -> report(1,Source.INDEPENDENT);
        var next = UUID.randomUUID();
        assertTrue(start(next).run(next).hasVerifiedCandidate());
    }

    @Test void mctsSelectsByUctAndPropagatesSeparateSimulationRewards() {
        strategy = "MCTS";
        assertThrows(IllegalArgumentException.class,() -> start(id));
        simulation = (s,c,r) -> new Metered<>(new RewardFunction.Simulation(
                c.draft().artifactReference().equals("artifact/a2") ? 1 : .25,"sim"),verify);
        budget = new ReasoningBudget(limit,3,4,2,2,Duration.ofMinutes(1));
        var result = start(id).run(id);
        var root = result.graph().get(1);
        assertEquals(root.id(),result.graph().get(2).candidate.parents().getFirst());
        assertEquals(4,result.graph().stream().filter(n -> n.candidate.depth()==0).mapToInt(n -> n.visits).sum());
        assertTrue(root.reward > 1);
        assertEquals(.44,root.utility(),1e-8);
        assertEquals(8,result.consumed().toolCalls());
    }

    @Test void staleBeforeSubmissionStopsWithoutSideEffects() {
        target = .4;
        var engine = start(id);
        engine.step(id);
        engine.step(id);
        new StateManager(store).updateResources(flow.load("total"),Map.of("second",30));
        var result = engine.run(id);
        assertEquals(STALE_CONTEXT,result.reason());
        assertEquals(STALE,result.graph().getFirst().status);
        assertEquals(0,submissions.get());
    }

    @Test void exhaustedSimulationBudgetPreservesVerifiedCandidate() {
        strategy = "MCTS";
        budget = new ReasoningBudget(generate.plus(verify),2,3,2,2,Duration.ofMinutes(1));
        simulation = (s,c,r) -> fail("No simulation budget");
        var result = start(id).run(id);
        assertEquals(BUDGET_EXHAUSTED,result.reason());
        assertTrue(result.hasVerifiedCandidate());
        assertNull(result.selected().simulation);
        assertEquals(1,result.consumed().toolCalls());
    }

    @Test void constrainedWorkersCannotDoubleSpendOrReplayLiveClaim() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        provider = request -> {
            calls.incrementAndGet();
            entered.countDown();
            try { assertTrue(release.await(5,TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
            return draft("a");
        };
        budget = new ReasoningBudget(generate,1,10,2,2,Duration.ofMinutes(1));
        var engine = start(id);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var worker = pool.submit(() -> engine.step(id));
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                assertEquals(Usage.ZERO,engine().replay(id).remaining());
                assertThrows(IllegalStateException.class,() -> engine().step(id));
            } finally { release.countDown(); }
            worker.get();
        }
        var result = engine.run(id);
        assertEquals(BUDGET_EXHAUSTED,result.reason());
        assertEquals(1,calls.get());
        assertEquals(0,tests.get());
        assertNull(result.selected());
        assertEquals(50,result.consumed().micros());
    }

    @Test void failingCallsConsumeReservationAndStopRepeating() {
        budget = new ReasoningBudget(limit,2,10,5,2,Duration.ofMinutes(1));
        provider = request -> { throw new IllegalStateException("Unavailable"); };
        var engine = start(id);
        var result = engine.run(id);
        assertEquals(ESCALATED,result.reason());
        assertEquals(3,result.consumed().llmCalls());
        assertEquals(300,result.consumed().micros());
        assertEquals("REPEATED_FAILURE",engine.replay(id).detail);
        assertEquals(classifier.FailureType.INFRASTRUCTURE_ERROR,engine.history(id).getFirst().failure().type());
    }

    @Test void permissionDenialAndPolicyChangesBlockApproval() {
        target = .4;
        permitted = false;
        assertEquals(Decision.REJECT,start(id).run(id).decision());
        assertEquals(0,submissions.get());
        var next = UUID.randomUUID();
        start(next);
        policyVersion = "p2";
        assertEquals(STALE_CONTEXT,engine().run(next).reason());
    }

    @Test void requestNegotiationOpensExistingNegotiation() {
        ruling = Decision.REQUEST_NEGOTIATION;
        target = .4;
        assertEquals(ruling,start(id).run(id).decision());
        var decision = recovery.Journal.key("reasoning-decision/" + id);
        var negotiation = recovery.Journal.key("negotiation/" + decision);
        assertEquals(decision,flow.negotiations().session("total",negotiation).decisionId());
    }

    @Test void reconsiderRejectedArtifactWithNewInputsWithoutRegeneration() {
        strategy = "SEQUENTIAL";
        validator = (s,c) -> Map.of("accuracy",check(s.context().inputs().get("first").equals("90")
                ? Verdict.FAIL : Verdict.PASS,false));
        var engine = start(id);
        var rejected = engine.run(id).rejected().getFirst();
        new StateManager(store).updateResources(flow.load("total"),Map.of("first",80));
        target = .4;
        var next = UUID.randomUUID();
        engine.reconsider(next,new Origin(id,rejected.id()),requirements,Set.of("first","second"),budget,settings());
        var result = engine.run(next);
        assertEquals(Operation.REVALIDATE,result.selected().candidate.operation());
        assertEquals(rejected.candidate.draft(),result.selected().candidate.draft());
        assertNotEquals(rejected.candidate.snapshotId(),result.selected().evaluation.snapshotId());
        assertEquals(1,calls.get());
        assertEquals(1,tests.get());
        assertEquals(REJECTED,engine.result(id).rejected().getFirst().status);
    }

    @Test void diagnosticPassesThroughThePlatformClassifier() {
        collector = (s,c,r) -> new Metered<>(new EvidenceCollector.Report(
                Map.of("accuracy",check(Verdict.FAIL,false)),Map.of(),List.of(),
                new classifier.FailureContext(100,90,List.of("Requirement specifies 100",
                        "Architecture supports 100","Implementation returns 90"))),verify);
        var engine = start(id);
        engine.run(id);
        assertEquals("Developer",engine.history(id).getFirst().failure().recommendedAgent());
    }

    @Test void newTaskStepCannotInheritAnotherRolesProposal() {
        target = .4;
        var engine = start(id);
        engine.step(id);
        flow.step("total");
        assertEquals(STALE_CONTEXT,engine.run(id).reason());
        assertEquals(0,submissions.get());
    }

    @Test void domainReviewSurvivesUnrelatedContextChanges() {
        target = .4;
        ruling = Decision.REQUEST_REVISION;
        var engine = start(id);
        engine.step(id);
        new StateManager(store).updateResources(flow.load("total"),Map.of("notes","Unrelated"));
        assertEquals(ruling,engine.run(id).decision());
        assertEquals(1,submissions.get());
    }

    @Test void failedVerificationCannotUseSimulationAsReplacement() {
        strategy = "MCTS";
        simulation = (s,c,r) -> { throw new IllegalStateException("Simulation unavailable"); };
        var result = start(id).run(id);
        assertNull(result.selected());
        assertEquals(0,submissions.get());
    }

    @Test void cancellationAvoidsFurtherCalls() {
        var engine = start(id);
        engine.step(id);
        engine.cancel(id);
        assertEquals(CANCELLED,engine.run(id).reason());
        assertEquals(0,tests.get());
    }

    @Test void postgresReconnectAndReplayNeverInvokeAdapters(@TempDir Path directory) throws Exception {
        target = .4;
        try (var postgres = LocalPostgres.start(directory.resolve("postgres"))) {
            try (var db = postgres.getPostgresDatabase().getConnection()) {
                setup(new PostgreSqlEventStore(db,new recovery.MockStrategyVectorStore()));
                start(id).step(id);
            }
            try (var db = postgres.getPostgresDatabase().getConnection()) {
                flow = new SdlcWorkflow(new PostgreSqlEventStore(db,new recovery.MockStrategyVectorStore()));
                var engine = engine();
                assertEquals(GENERATED,engine.replay(id).nodes.getFirst().status);
                assertEquals(1,calls.get());
                assertEquals(0,tests.get());
                assertEquals(Decision.APPROVE,engine.run(id).decision());
                assertEquals(Decision.APPROVE,engine.run(id).decision());
                assertEquals(1,calls.get());
                assertEquals(1,tests.get());
                assertEquals(1,submissions.get());
            }
        }
    }
}
