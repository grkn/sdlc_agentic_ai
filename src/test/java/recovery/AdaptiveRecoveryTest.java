package recovery;

import classifier.FailureType;
import agents.AgentRegistry;
import decision.DependencyType;
import domain.TaskIds;
import execution.ExecutionCharacteristics;
import execution.ExecutionStatus;
import org.junit.jupiter.api.*;
import recovery.planning.*;
import recovery.planning.RecoveryPlan.*;
import runtime.SdlcWorkflow;
import sideeffect.*;
import state.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static recovery.Hierarchy.Scope.*;
import static recovery.Impact.Severity.*;
import static execution.ExecutionCharacteristics.Reversibility.*;
import static sideeffect.SideEffect.Source.*;

class AdaptiveRecoveryTest {
    final UUID project = UUID.randomUUID(), workflow = UUID.randomUUID(), sibling = UUID.randomUUID();
    final UUID task = TaskIds.from("invoice"), other = TaskIds.from("shipping");
    final InMemoryEventStore store = new InMemoryEventStore();
    final SdlcWorkflow flow = new SdlcWorkflow(store);
    final RecoveryCoordinator coordinator = flow.recovery(project);
    final RecoveryBudget budget = new RecoveryBudget(8, 2, 2, 50, Duration.ofMinutes(10));
    final Instant start = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach void setup() {
        flow.create("invoice", 90, 10, false);
        flow.create("shipping", 3, 5, false);
        coordinator.write(project, j -> {
            var h = new Hierarchy(j);
            h.create(project, PROJECT, null, "Store");
            h.create(workflow, WORKFLOW, project, "Invoice");
            h.create(sibling, WORKFLOW, project, "Shipping");
            return project;
        });
        coordinator.attach(workflow, "invoice");
        coordinator.attach(sibling, "shipping");
    }

    Journal at(long seconds) {
        return new Journal(store, project, Clock.fixed(start.plusSeconds(seconds), ZoneOffset.UTC), project);
    }

    Impact.Input input(UUID cause, Impact.Severity severity) {
        return new Impact.Input(cause, new Impact.Factors(DependencyType.DATA, ExecutionStatus.RESERVED, REVERSIBLE,
                Set.of(), 1, 0, 0, 0, 0), severity, List.of("agent-report"), false, false, false);
    }

    @Test void criticalEscalatesImmediatelyAndRequiresStabilityPlusApproval() {
        var cause = UUID.randomUUID();
        var j = at(0);
        assertEquals(CRITICAL, coordinator.impact(j).assess(task, input(cause, CRITICAL)).effective());
        j.commit();
        assertThrows(IllegalStateException.class, () -> flow.step("invoice"));
        flow.step("shipping");
        var lower = at(1);
        assertEquals(CRITICAL, coordinator.impact(lower).resolve(task, cause).effective());
        lower.commit();
        var unstable = at(299);
        assertThrows(IllegalStateException.class, () -> coordinator.impact(unstable).approve(task, "owner", "review"));
        var stable = at(301);
        assertEquals(NONE, coordinator.impact(stable).refresh(task).effective());
        assertFalse(new Hierarchy(stable).holds(task).isEmpty());
        coordinator.impact(stable).approve(task, "owner", "verified");
        stable.commit();
        flow.step("invoice");
    }

    @Test void independentHoldsAndCumulativeRisk() {
        var j = at(0);
        var a = UUID.randomUUID();
        var h = new Hierarchy(j);
        h.suspend(project, a);
        var assessment = coordinator.impact(j);
        assessment.assess(task, input(task, HIGH));
        assertEquals(HIGH, assessment.assess(task, input(task, HIGH)).effective());
        assertEquals(CRITICAL, assessment.assess(task, input(other, HIGH)).effective());
        h.approve(project, a, "operator", "OK");
        assertFalse(h.holds(task).isEmpty());
        assertTrue(h.holds(other).isEmpty());
    }

    @Test void hardCycleNeedsNegotiationWhileSoftEdgesDoNotBlock() {
        var j = at(0);
        var h = new Hierarchy(j);
        h.dependency(workflow, sibling, DependencyType.SOFT, Hierarchy.Condition.ARTIFACT_AVAILABLE, task);
        assertTrue(h.holds(task).isEmpty());
        h.dependency(workflow, sibling, DependencyType.HARD, Hierarchy.Condition.WORKFLOW_COMPLETED, sibling);
        var cycle = h.dependency(sibling, workflow, DependencyType.HARD, Hierarchy.Condition.WORKFLOW_COMPLETED, workflow);
        assertNotNull(j.require(cycle, Hierarchy.Dependency.class).negotiation());
        assertThrows(IllegalArgumentException.class, () -> h.satisfy(cycle, Hierarchy.Condition.WORKFLOW_COMPLETED, workflow));
        assertFalse(h.holds(other).isEmpty());
    }

    @Test void completionRequiresActualTaskResultsAndPreservesLineage() {
        var verified = new Hierarchy.Completion(true,true,true,true,true,true,true);
        assertThrows(IllegalStateException.class, () -> coordinator.complete(workflow, verified));
        flow.run("invoice");
        coordinator.complete(workflow, verified);
        var next = coordinator.write(task, j -> new Hierarchy(j).change(workflow, Hierarchy.Strategy.CREATE_SUCCESSOR_WORKFLOW));
        assertEquals(workflow, coordinator.read().require(next, Hierarchy.Unit.class).predecessor());
    }

    @Test void lostEffectResponseBlocksOnlyItsTaskAndDoesNotDispatchTwice() {
        var exec = flow.step("invoice").lastEvent().eventId();
        var id = coordinator.write(exec, j -> {
            var tracker = new SideEffectTracker(j);
            var step = tracker.step(task,exec,1,"send",new ExecutionCharacteristics(IRREVERSIBLE,false,false,true));
            tracker.move(step, SideEffectTracker.StepStatus.RUNNING);
            return tracker.register(step,"send-once",SideEffect.Type.NOTIFICATION,"notice",Set.of(),
                    new SideEffect.Evidence(AGENT_DECLARED,"send","Developer"));
        });
        var runtime = new EffectRuntime(coordinator);
        var result = runtime.dispatch(id, e -> {
            assertEquals(SideEffect.Status.IN_PROGRESS,coordinator.read().require(id,SideEffect.class).status());
            assertTrue(store.history(project).stream().anyMatch(entry -> entry.type().equals("SIDE_EFFECT_INTENDED")));
            throw new IllegalStateException("lost reply");
        });
        assertEquals(SideEffect.Status.UNKNOWN,result.status());
        assertThrows(IllegalStateException.class, () -> runtime.dispatch(id, e -> fail()));
        assertFalse(new Hierarchy(coordinator.read()).holds(task).isEmpty());
        assertTrue(new Hierarchy(coordinator.read()).holds(other).isEmpty());
        runtime.verify(id,e -> new EffectRuntime.Observation(SideEffect.Status.APPLIED,"receipt"));
        assertTrue(new Hierarchy(coordinator.read()).holds(task).isEmpty());
    }

    @Test void effectEvidenceAndReverseCompensationOrder() {
        var j = at(0);
        var tracker = new SideEffectTracker(j);
        var id = tracker.step(task, flow.step("invoice").lastEvent().eventId(), 1, "publish",
                new ExecutionCharacteristics(REVERSIBLE,true,true,true));
        tracker.move(id, SideEffectTracker.StepStatus.RUNNING);
        var declared = new SideEffect.Evidence(AGENT_DECLARED, "plan", "Developer");
        var proof = new SideEffect.Evidence(RUNTIME_OBSERVED, "receipt", "runtime");
        var a = tracker.register(id,"first",SideEffect.Type.DATABASE_CHANGE,"db",Set.of(),declared);
        tracker.observe(a,SideEffect.Status.IN_PROGRESS,proof);
        tracker.observe(a,SideEffect.Status.APPLIED,proof);
        var b = tracker.register(id,"second",SideEffect.Type.DEPLOYMENT,"app",Set.of(a),
                new SideEffect.Evidence(GRAPH_DERIVED, "candidate", "graph"));
        j.commit();
        assertThrows(IllegalStateException.class, () -> flow.step("invoice"));
        flow.step("shipping");
        var later = at(5);
        var t = new SideEffectTracker(later);
        assertThrows(IllegalStateException.class, () -> t.observe(b,SideEffect.Status.APPLIED,proof));
        t.observe(b,SideEffect.Status.APPLIED,new SideEffect.Evidence(HUMAN, "verified", "owner"));
        t.compensate(a, SideEffect.Undo.REQUIRED, proof);
        assertThrows(IllegalStateException.class, () -> t.compensate(a, SideEffect.Undo.RUNNING, proof));
        t.compensate(b, SideEffect.Undo.REQUIRED, proof);
        t.compensate(b, SideEffect.Undo.RUNNING, proof);
        t.compensate(b, SideEffect.Undo.SUCCEEDED, proof);
        t.compensate(a, SideEffect.Undo.RUNNING, proof);
        assertEquals(SideEffect.Status.APPLIED,later.require(b, SideEffect.class).status());
        assertTrue(new Hierarchy(later).holds(task).isEmpty());
    }

    Action action(UUID key, Set<UUID> needs, String revision) {
        return new Action(key, Kind.REVALIDATE, task, needs, LOW, revision);
    }

    @Test void replanPreservesOnlyUnaffectedResultsAndBudget() {
        var j = at(0);
        var p = coordinator.planner(j);
        UUID plan = UUID.randomUUID(), a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        var first = action(a,Set.of(),"v1");
        var second = action(b,Set.of(),"v1");
        var last = action(c,Set.of(a,b),"v1");
        assertThrows(IllegalArgumentException.class, () -> p.plan(plan,budget,List.of(action(a,Set.of(b),"1"),action(b,Set.of(a),"1"))));
        p.plan(plan,budget,List.of(first,second,last));
        var claim = p.claim(plan,Set.of(a,b));
        for (var id : List.of(a,b)) p.finish(plan,id,claim.results().get(id).attemptId(),null,"ok");
        var end = p.claim(plan,Set.of(c));
        p.finish(plan,c,end.results().get(c).attemptId(),null,"ok");
        j.commit();
        var again = coordinator.planner(at(5));
        var v2 = again.plan(plan,budget,List.of(first,action(b,Set.of(),"v2"),last));
        assertEquals(2,v2.version());
        assertEquals(3,v2.attempts());
        assertEquals(Set.of(a),v2.results().keySet());
        assertEquals(b,v2.ready(start.plusSeconds(5)).getFirst().id());
    }

    @Test void partialRecoveryDoesNotRetryAnAmbiguousResult() {
        var id = UUID.randomUUID();
        var a = action(task, Set.of(), "1");
        var b = action(other, Set.of(), "1");
        coordinator.write(id,j -> coordinator.planner(j).plan(id,budget,List.of(a,b)));
        var p = coordinator.dispatch(id,task, action -> { throw new IllegalStateException("missing response"); });
        assertEquals(Status.WAITING_FOR_HUMAN,p.results().get(task).status());
        assertEquals(List.of(b),p.ready(Instant.now()));
        assertThrows(IllegalStateException.class, () -> coordinator.dispatch(id,task, action -> fail()));
        assertTrue(coordinator.dispatch(id,other, action -> new RecoveryCoordinator.Result(null,"verified")).done(other));
    }

    @Test void retryBudgetAndMandatoryPolicyCannotBeBypassed() {
        var p = coordinator.planner(at(0));
        var id = UUID.randomUUID();
        var a = action(task, Set.of(), "1");
        p.plan(id,new RecoveryBudget(1,0,0,0,Duration.ofSeconds(3)),List.of(a));
        var claim = p.claim(id,Set.of(task));
        assertTrue(p.finish(id,task,claim.results().get(task).attemptId(),FailureType.INFRASTRUCTURE_ERROR,"timeout").escalated());
        var restricted = new RecoveryPlanner(at(0), act -> !act.id().equals(other),
                (mandatory, remaining) -> new RecoveryPlanner.Proposal(List.of(action(other, Set.of(), "x")),5));
        assertThrows(SecurityException.class, () -> restricted.plan(id,budget,List.of(a)));
    }

    @Test void keepPrunesOnlyTheVerifiedArtifactPath(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp)
            throws Exception {
        var producer = flow.step("invoice").lastEvent().eventId();
        flow.step("invoice");
        var published = flow.artifacts(new artifact.LocalArtifactStore(temp)).save("invoice", "api",
                artifact.ArtifactType.DOCUMENT, "text/plain", new java.io.ByteArrayInputStream(new byte[]{1}));
        flow.step("shipping");
        flow.step("shipping");
        var consumer = flow.step("shipping").lastEvent().eventId();
        var j = at(0);
        var graph = coordinator.graph(j);
        graph.link(producer,consumer,DependencyType.HARD,published);
        new StateManager(store).updateResources(flow.load("invoice"),Map.of("first",91));
        var change = store.getEvents(task).getLast().eventId();
        var report = graph.analyze(task,"first",change);
        assertTrue(report.executions().contains(consumer));
        assertFalse(new Hierarchy(j).holds(other).isEmpty());
        var review = report.reviews().iterator().next();
        var request = j.require(review,ImpactGraph.Review.class);
        var agents = AgentRegistry.standard();
        var engine = new negotiation.NegotiationEngine(store,agents);
        var author = agents.forAction(domain.Action.DEFINE_REQUIREMENT);
        var approver = agents.forAction(domain.Action.DESIGN);
        var decision = UUID.randomUUID();
        engine.submit(flow.load("invoice"),author,new negotiation.NegotiationMessage(UUID.randomUUID(),
                request.negotiation(),author.getName(),decision,negotiation.NegotiationMessageType.PROPOSAL,
                "Keep API",List.of(review+"/KEEP"),1,Instant.now()),Set.of("artifact:api"));
        engine.submit("invoice",approver,new negotiation.NegotiationMessage(UUID.randomUUID(),
                request.negotiation(),approver.getName(),decision,negotiation.NegotiationMessageType.ACCEPTANCE,
                "Compatible",List.of(),1,Instant.now()));
        graph.conclude(review,ImpactGraph.Outcome.KEEP,task,engine);
        assertTrue(new Hierarchy(j).holds(other).isEmpty());
        assertFalse(graph.analyze(task,"first",change).executions().contains(consumer));
        graph.link(producer,consumer,DependencyType.HARD,null);
        assertTrue(graph.analyze(task,"first",change).executions().contains(consumer));
    }

    @Test void parallelActionsAreClaimedBeforeCallbacksAndJoinIndependently() {
        var id = UUID.randomUUID();
        coordinator.write(id, j -> coordinator.planner(j).plan(id,budget,
                List.of(action(task,Set.of(),"1"),action(other,Set.of(),"1"))));
        var gate = new java.util.concurrent.CountDownLatch(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var finished = coordinator.parallel(id,Set.of(task,other),pool,a -> {
                assertEquals(Status.RUNNING,coordinator.read().require(id,RecoveryPlan.class).results().get(a.id()).status());
                gate.countDown();
                try { assertTrue(gate.await(3,java.util.concurrent.TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { throw new IllegalStateException(interrupted); }
                return new RecoveryCoordinator.Result(null,"verified");
            });
            assertTrue(finished.complete());
        }
    }

    @Test void scheduledReviewFencesCriticalWorkAndReplansOnNewChanges() {
        flow.step("invoice");
        flow.step("invoice");
        var states = new StateManager(store);
        flow.enableRecovery(budget, state -> new RecoveryCoordinator.Advice(CRITICAL,100,0,0,false,List.of("review")));
        states.updateResources(flow.load("invoice"),Map.of("first",91));
        var before = flow.load("invoice");
        assertEquals(before,flow.step("invoice"));
        var plan = coordinator.read().all(RecoveryPlan.class).findFirst().orElseThrow();
        states.updateResources(before,Map.of("first",92));
        flow.step("invoice");
        assertEquals(2,coordinator.read().require(plan.id(),RecoveryPlan.class).version());
        flow.step("shipping");
        assertTrue(flow.load("shipping").lastEvent().type().startsAction());
    }

    @Test void resourceEditsTraverseCrossWorkflowEdgesAndAreDeduplicated() {
        var src = flow.step("invoice").lastEvent().eventId();
        flow.step("invoice");
        var dst = flow.step("shipping").lastEvent().eventId();
        coordinator.write(task, j -> {
            coordinator.graph(j).link(src, dst, DependencyType.HARD, null);
            return src;
        });
        new StateManager(store).updateResources(flow.load("invoice"), Map.of("first",99));
        var incident = coordinator.scan(task,RecoveryCoordinator.Advice.defaults(),budget).getFirst();
        assertEquals(project,incident.report().scope());
        assertEquals(Set.of(src,dst),incident.report().executions());
        assertTrue(coordinator.scan(task,RecoveryCoordinator.Advice.defaults(),budget).isEmpty());
        assertEquals(2,coordinator.read().require(incident.plan(),RecoveryPlan.class).ready(Instant.now()).size());
    }
}
