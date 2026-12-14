package runtime;

import agents.AgentRegistry;
import agents.ArchitectAgent;
import agents.DeveloperAgent;
import agents.ProductOwnerAgent;
import agents.TesterAgent;
import artifact.ArtifactType;
import artifact.LocalArtifactStore;
import classifier.EvidenceFailureClassifier;
import classifier.FailureContext;
import classifier.FailureType;
import com.fasterxml.jackson.databind.ObjectMapper;
import domain.Action;
import domain.Agent;
import domain.AgentContext;
import domain.AgentEvent;
import domain.AgentState;
import domain.EventType;
import domain.TaskIds;
import domain.AgentResult;
import domain.TaskStatus;
import domain.TransitionProposal;
import decision.DecisionProvenance;
import execution.ExternalAgent;
import execution.ExecutionPrecondition;
import execution.ExecutionStatus;
import execution.CompensationStatus;
import execution.StopOutcome;
import execution.CancellationStatus;
import execution.ReconciliationService;
import execution.SdlcScheduler;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import decision.DecisionStatus;
import decision.DecisionDependencyGraph;
import decision.DependencyType;
import negotiation.NegotiationEngine;
import negotiation.NegotiationMessage;
import negotiation.NegotiationMessageType;
import negotiation.NegotiationSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import policy.SdlcPolicyEngine;
import state.ConcurrencyConflictException;
import state.EventStore;
import state.InMemoryEventStore;
import state.LocalPostgres;
import state.PostgreSqlEventStore;
import state.StateManager;

import static org.junit.jupiter.api.Assertions.*;

class SdlcWorkflowTest {
    @TempDir static Path directory;
    private static EmbeddedPostgres postgres;
    private final List<Connection> connections = new java.util.ArrayList<>();

    @BeforeAll
    static void startPostgres() throws IOException {
        postgres = LocalPostgres.start(directory.resolve("postgres"));
    }

    @AfterAll
    static void stopPostgres() throws IOException {
        if (postgres != null) {
            postgres.close();
        }
    }

    private PostgreSqlEventStore openStore() throws SQLException {
        var connection = postgres.getPostgresDatabase().getConnection();
        connections.add(connection);
        return new PostgreSqlEventStore(connection, new recovery.MockStrategyVectorStore());
    }

    @AfterEach
    void closeConnections() throws SQLException {
        for (var connection : connections) {
            connection.close();
        }
    }

    @Test
    void classifiedBranchAndEvidenceSurvivePostgresReconnect() throws Exception {
        var project = UUID.randomUUID();
        var id = UUID.randomUUID();
        var key = UUID.randomUUID();
        var control = new SdlcWorkflow(openStore()).recovery(project);
        var budget = new recovery.planning.RecoveryBudget(4, 2, 1, 0, java.time.Duration.ofMinutes(5));
        var action = new recovery.planning.RecoveryPlan.Action(key, recovery.planning.RecoveryPlan.Kind.REPLAN,
                UUID.randomUUID(), Set.of(), recovery.Impact.Severity.LOW, "v1");
        control.write(id, j -> control.planner(j).plan(id, budget, List.of(action)));
        var context = new FailureContext(100, 90, List.of("Requirement specifies 100",
                "Architecture supports 100", "Implementation returns 90"));
        var result = recovery.RecoveryCoordinator.Result.failed(context, List.of("assertion/1"));
        var revised = control.dispatch(id, key, a -> result);
        var fresh = new SdlcWorkflow(openStore()).recovery(project);
        var journal = fresh.read();
        var route = journal.all(recovery.planning.RecoveryPlanner.FailureRoute.class).findFirst().orElseThrow();
        assertEquals(2, route.toVersion());
        assertEquals("Developer", route.diagnosis().recommendedAgent());
        assertEquals(List.of("assertion/1"), new recovery.planning.FailureMemory(journal).history(id).getFirst().evidence());
        assertEquals(revised, fresh.record(id, key, route.deliveryId(), result));
    }

    @Test
    void projectJournalSurvivesReconnectAndFencesOtherWorkers() throws Exception {
        var store = openStore();
        var project = UUID.randomUUID();
        var workflow = UUID.randomUUID();
        var cause = UUID.randomUUID();
        var name = "recovery-pg";
        var flow = new SdlcWorkflow(store);
        flow.create(name,90,10,false);
        var coordinator = flow.recovery(project);
        coordinator.write(project, j -> {
            var h = new recovery.Hierarchy(j);
            h.create(project, recovery.Hierarchy.Scope.PROJECT, null, "Example");
            h.create(workflow, recovery.Hierarchy.Scope.WORKFLOW, project, "Orders");
            return project;
        });
        coordinator.attach(workflow,name);
        var pending = flow.step(name);
        var restarted = new SdlcWorkflow(openStore());
        var concurrent = restarted.recovery(project).read();
        new recovery.Hierarchy(concurrent).suspend(workflow,UUID.randomUUID());
        coordinator.write(cause, j -> {
            new recovery.Hierarchy(j).suspend(project,cause);
            return cause;
        });
        assertThrows(state.ConcurrencyConflictException.class,concurrent::commit);
        assertThrows(IllegalStateException.class, () -> restarted.step(name));
        assertEquals(pending,restarted.load(name));
        restarted.recovery(project).write(cause, j -> {
            new recovery.Hierarchy(j).approve(project,cause,"owner","reviewed");
            return cause;
        });
        restarted.step(name);
        var guard = flow.executions().reservation(pending.lastEvent().eventId()).guard();
        assertEquals(3,guard.projectFence());
        assertEquals(1,guard.workflowFence());
        var budget = new recovery.planning.RecoveryBudget(4,1,1,100,java.time.Duration.ofMinutes(2));
        new StateManager(store).updateResources(flow.load(name),Map.of("first",99));
        var incident = coordinator.scan(pending.taskId(),recovery.RecoveryCoordinator.Advice.defaults(),budget).getFirst();
        var plan = restarted.recovery(project).read().require(incident.plan(),recovery.planning.RecoveryPlan.class);
        assertEquals(budget,plan.budget());
        assertEquals(1,plan.ready(Instant.now()).size());
        var key = plan.ready(Instant.now()).getFirst().id();
        coordinator.dispatch(plan.id(),key,a -> new recovery.RecoveryCoordinator.Result(
                classifier.FailureType.IMPLEMENTATION_ERROR,"invalid contract",List.of("artifact:test-report")));
        var fresh = new SdlcWorkflow(openStore()).recovery(project);
        var attempt = fresh.hybrid().observe(plan.id()).reflection().attempts().getFirst();
        assertEquals(recovery.planning.AttemptOutcome.FAILED,attempt.outcome());
        assertEquals(List.of("artifact:test-report"),attempt.evidenceReferences());
        var remembered = fresh.hybrid().observe(plan.id()).reflection().memory().getFirst();
        assertEquals(attempt.failureSignature(),remembered.signature());
        assertEquals(attempt.evidenceReferences(),remembered.evidence());
        assertEquals(key,remembered.actionId());
        assertThrows(recovery.planning.RepeatedStrategyException.class, () -> fresh.write(cause,
                journal -> fresh.planner(journal).plan(plan.id(),budget,List.copyOf(plan.actions().values()))));
    }

    @Test
    void legacyCompensatedReceiptIsMigratedOnce() throws Exception {
        try (var conn = postgres.getPostgresDatabase().getConnection(); var sql = conn.createStatement()) {
            sql.execute("CREATE SCHEMA lifecycle_legacy");
            sql.execute("SET search_path TO lifecycle_legacy");
            var workflow = new SdlcWorkflow(new PostgreSqlEventStore(conn));
            workflow.create("lifecycle", 90, 10, false);
            var id = workflow.step("lifecycle").lastEvent().eventId();
            workflow.step("lifecycle");
            assertEquals(1, sql.executeUpdate("""
                    UPDATE execution_reservation SET status = 'COMPENSATED',
                        payload = (payload - 'compensation' - 'cancellationStatus')
                            || jsonb_build_object('status', 'COMPENSATED', 'external', true)
                    """));
            var migrated = new PostgreSqlEventStore(conn).reservation(id).orElseThrow();
            assertEquals(ExecutionStatus.APPLIED_UNCOMMITTED, migrated.status());
            assertEquals(CompensationStatus.COMPENSATED, migrated.compensation().status());
            assertEquals(CancellationStatus.NONE, migrated.cancellationStatus());
            assertEquals(migrated, new PostgreSqlEventStore(conn).reservation(id).orElseThrow());
        }
    }

    @Test
    void onlyOnePostgresWorkerDispatchesAndTheDestinationReceivesTheAcceptedDecision() throws Exception {
        String task = "leased-external";
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var received = new java.util.concurrent.atomic.AtomicReference<ExecutionPrecondition>();
        ExternalAgent owner = new ExternalAgent() {
            public String getName() { return "Product Owner"; }
            public AgentResult execute(AgentContext context, ExecutionPrecondition condition) {
                calls.incrementAndGet();
                received.set(condition);
                entered.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return new ProductOwnerAgent().execute(context);
            }
        };
        var architect = new ArchitectAgent();
        var tester = new TesterAgent();
        var agents = new AgentRegistry(owner, architect, new DeveloperAgent(), tester);
        var first = new SdlcWorkflow(openStore(), agents, 2);
        var second = new SdlcWorkflow(openStore(), agents, 2);
        first.create(task, 90, 10, false);
        var parent = UUID.randomUUID();
        var child = UUID.randomUUID();
        var negotiation = first.negotiations();
        for (var id : List.of(parent, child)) {
            var sessionId = UUID.randomUUID();
            var proposal = new NegotiationMessage(UUID.randomUUID(), sessionId, architect.getName(), id,
                    NegotiationMessageType.PROPOSAL, "Define contract", List.of("spec:1"), 1, Instant.now());
            var resource = id.equals(parent) ? "first" : DecisionDependencyGraph.key(parent);
            negotiation.submit(first.load(task), architect, proposal, Map.of(resource, DependencyType.HARD),
                    new DecisionProvenance.Generation("example-model", "prompt-7", "policy-3"));
            second.negotiations().submit(task, tester, new NegotiationMessage(UUID.randomUUID(), sessionId,
                    tester.getName(), id, NegotiationMessageType.ACCEPTANCE, "Verified",
                    List.of("spec:1", "test:2"), 1, Instant.now()));
            var provenance = negotiation.graph(task).require(id).provenance();
            assertEquals(id, provenance.decisionId());
            assertEquals(sessionId, provenance.negotiationId());
            assertEquals(proposal.messageId(), provenance.contextSnapshotId());
            assertEquals(List.of("spec:1", "test:2"), provenance.evidenceReferences());
            assertEquals(id.equals(parent) ? List.of() : List.of(parent), provenance.parentDecisionIds());
            assertEquals("example-model", provenance.modelId());
            assertEquals("prompt-7", provenance.promptVersion());
            assertEquals("policy-3", provenance.policyVersion());
        }
        first.executionGuard().bind(task, Action.DEFINE_REQUIREMENT, child);
        var pending = first.step(task);
        var execution = pending.lastEvent().eventId();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var future = pool.submit(() -> first.step(task));
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                assertEquals(ExecutionStatus.RUNNING, second.executions().reservation(execution).status());
                assertThrows(IllegalStateException.class, () -> second.step(task));
            } finally {
                release.countDown();
            }
            assertEquals(TaskStatus.REQUIREMENTS_READY, future.get(10, TimeUnit.SECONDS).agentState().status());
        }
        var receipt = new SdlcWorkflow(openStore()).executions().reservation(execution);
        assertEquals(ExecutionStatus.SUCCEEDED, receipt.status());
        assertEquals(1, calls.get());
        assertEquals(child, received.get().decisionId());
        assertEquals(negotiation.graph(task).require(child).reference().version(), received.get().expectedDecisionVersion());
        assertEquals(receipt.precondition(), received.get());
        assertEquals(2, receipt.dependencies().size());
        assertEquals("first", receipt.dependencies().getLast().dependencyId());

        var writer = new StateManager(openStore());
        writer.updateResources(writer.load(task), Map.of("first", 91));
        assertEquals(DecisionStatus.STALE, negotiation.decisionValidity(task, child));
        assertEquals(receipt, second.executions().reservation(execution));
        assertEquals(StopOutcome.REVIEW_EFFECT, second.executions().revalidate(execution));
        assertEquals(CancellationStatus.NONE, receipt.cancellationStatus());
        assertEquals(CompensationStatus.NONE, receipt.compensation().status());
        first.executions().requestCompensation(execution);
        second.executions().compensate(execution, (claim, key) -> {
            assertTrue(claim.compensation().fencingToken() > receipt.fencingToken());
            assertEquals(receipt.reservationId(), claim.reservationId());
        });
        var restored = new SdlcWorkflow(openStore()).executions().reservation(execution);
        assertEquals(ExecutionStatus.SUCCEEDED, restored.status());
        assertEquals(CompensationStatus.COMPENSATED, restored.compensation().status());
        assertEquals(CancellationStatus.NONE, restored.cancellationStatus());
        assertEquals(DecisionStatus.STALE, negotiation.decisionValidity(task, child));
    }

    @Test
    void failedExternalResultInsertRollsBackTheSuccessReceipt() throws Exception {
        var conn = postgres.getPostgresDatabase().getConnection();
        connections.add(conn);
        try (var sql = conn.createStatement()) {
            sql.execute("CREATE SCHEMA reservation_rollback");
            sql.execute("SET search_path TO reservation_rollback");
            var store = new PostgreSqlEventStore(conn);
            sql.execute("ALTER TABLE agent_event ADD CHECK (event_type <> 'REQUIREMENT_DEFINED')");
            ExternalAgent owner = new ExternalAgent() {
                public String getName() { return "Product Owner"; }
                public AgentResult execute(AgentContext ctx, ExecutionPrecondition precondition) {
                    return new ProductOwnerAgent().execute(ctx);
                }
            };
            var workflow = new SdlcWorkflow(store, new AgentRegistry(owner, new ArchitectAgent(),
                    new DeveloperAgent(), new TesterAgent()), 2);
            workflow.create("rollback-claim", 90, 10, false);
            var pending = workflow.step("rollback-claim");
            assertThrows(IllegalStateException.class, () -> workflow.step("rollback-claim"));
            assertEquals(pending, workflow.load("rollback-claim"));
            var id = pending.lastEvent().eventId();
            assertEquals(ExecutionStatus.UNKNOWN, workflow.executions().reservation(id).status());
            assertThrows(IllegalStateException.class, () -> workflow.executions().reconcile(id,
                    claim -> new ReconciliationService.Observation(ReconciliationService.Outcome.APPLIED,
                            new AgentResult(TaskStatus.REQUIREMENTS_READY, "Recovered"))));
            assertEquals(ExecutionStatus.RECONCILIATION_REQUIRED, workflow.executions().reservation(id).status());
            assertEquals(2, version(conn, pending.taskId()));
        }
    }

    @Test
    void allFourRolesFixAnAssertionAndReplayTheFinalState() throws SQLException {
        var store = openStore();
        var workflow = new SdlcWorkflow(store);
        workflow.create("invoice", 90, 10, true);
        var completed = workflow.run("invoice");
        var history = store.getEvents("invoice");
        assertEquals(EventType.TASK_CREATED, history.getFirst().type());
        assertEquals(List.of(EventType.TASK_CREATED, EventType.PRODUCT_OWNER_STARTED, EventType.REQUIREMENT_DEFINED,
                EventType.ARCHITECT_STARTED, EventType.DESIGN_COMPLETED, EventType.DEVELOPER_STARTED,
                EventType.CODE_GENERATED, EventType.TEST_STARTED, EventType.TEST_FAILED, EventType.FAILURE_CLASSIFIED,
                EventType.RETRY_REQUESTED, EventType.DEVELOPER_STARTED, EventType.CODE_GENERATED,
                EventType.TEST_STARTED, EventType.TEST_PASSED), history.stream().map(AgentEvent::type).toList());
        assertTrue(history.stream().allMatch(event -> event.schemaVersion() == 1));
        var results = history.stream().filter(e -> e.type().endsAction()).toList();
        assertEquals(List.of("Product Owner", "Architect", "Developer", "Tester", "Developer", "Tester"),
                results.stream().map(e -> e.payload().path("agentName").asText()).toList());
        assertEquals("FAILED", results.get(3).payload().path("status").asText());
        var classification = history.stream().filter(e -> e.type().equals(EventType.FAILURE_CLASSIFIED))
                .findFirst().orElseThrow();
        assertEquals("IMPLEMENTATION_ERROR", classification.payload().path("type").asText());
        assertEquals("Developer", classification.payload().path("recommendedAgent").asText());
        assertEquals("100", classification.payload().path("expected").asText());
        assertEquals("90", classification.payload().path("actual").asText());
        assertEquals("REWORK", results.get(4).payload().path("action").asText());
        assertEquals("COMPLETED", results.get(5).payload().path("status").asText());
        for (var result : results) {
            var scheduled = history.get((int) result.sequence() - 2);
            assertTrue(scheduled.type().startsAction());
            assertEquals(scheduled.eventId().toString(), result.payload().path("executionId").asText());
        }
        assertEquals(100, completed.sharedContext().get("actual"));
        assertEquals(1, completed.agentState().retryCount());
        var fresh = new SdlcWorkflow(openStore());
        assertEquals(5, completed.snapshots().size());
        assertFalse(fresh.requiresCognitiveRetry("invoice", Action.DESIGN));
        assertEquals(completed, fresh.load("invoice"));
        assertEquals(completed, fresh.run("invoice"));
        assertEquals(history, store.getEvents("invoice"));
    }

    @Test
    void concurrentPostgresContextUpdatePreservesTheOriginalDesignSnapshotAcrossReplay() throws SQLException {
        var store = openStore();
        var workflow = new SdlcWorkflow(store);
        workflow.create("context-replay", 90, 10, true);
        workflow.step("context-replay");
        workflow.step("context-replay");
        var pending = workflow.step("context-replay");
        assertEquals(EventType.ARCHITECT_STARTED, pending.lastEvent().type());

        var otherWriter = new StateManager(openStore());
        otherWriter.updateResources(pending, Map.of("frontend", "v2"));
        new SdlcScheduler(new StateManager(store), AgentRegistry.standard()).executePending(pending);

        var fresh = new SdlcWorkflow(openStore());
        var replayed = fresh.load("context-replay");
        assertEquals(6, replayed.agentState().version());
        assertEquals(4, replayed.snapshots().get(Action.DESIGN).stateVersion());
        assertEquals("v2", replayed.sharedContext().get("frontend"));
        assertFalse(fresh.requiresCognitiveRetry("context-replay", Action.DESIGN));
        otherWriter.updateResources(replayed, Map.of("acceptanceCriterion", "Updated criterion"));
        assertTrue(fresh.requiresCognitiveRetry("context-replay", Action.DESIGN));
    }

    @Test
    void concurrentNegotiationWritersDeduplicateAndRevalidateAfterConflicts() throws Exception {
        String task = "negotiation-race";
        var first = openStore();
        var second = openStore();
        var agents = AgentRegistry.standard();
        var architect = agents.forAction(Action.DESIGN);
        var tester = agents.forAction(Action.TEST);
        var developer = agents.forAction(Action.IMPLEMENT);
        var id = UUID.randomUUID();
        var decision = UUID.randomUUID();
        var proposal = new NegotiationMessage(UUID.randomUUID(), id, architect.getName(), decision,
                NegotiationMessageType.PROPOSAL, "Use checked addition", List.of(), 1, Instant.now());
        new SdlcWorkflow(first, agents, 2).create(task, 90, 10, false);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var ready = new CyclicBarrier(2);
            var left = new NegotiationEngine(synchronizeFirstAppend(first, ready), agents);
            var right = new NegotiationEngine(synchronizeFirstAppend(second, ready), agents);
            var a = pool.submit(() -> left.submit(task, architect, proposal));
            var b = pool.submit(() -> right.submit(task, architect, proposal));
            assertEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertEquals(2, first.getEvents(task).size());

            var evidence = new NegotiationMessage(UUID.randomUUID(), id, tester.getName(), decision,
                    NegotiationMessageType.EVIDENCE, "Boundary test passed", List.of("test:overflow"), 1, Instant.now());
            var objection = new NegotiationMessage(UUID.randomUUID(), id, developer.getName(), decision,
                    NegotiationMessageType.OBJECTION, "The adapter still truncates input", List.of(), 1, Instant.now());
            var nextLeft = new NegotiationEngine(synchronizeFirstAppend(first, ready), agents);
            var nextRight = new NegotiationEngine(synchronizeFirstAppend(second, ready), agents);
            var c = pool.submit(() -> nextLeft.submit(task, tester, evidence));
            var d = pool.submit(() -> nextRight.submit(task, developer, objection));
            c.get(10, TimeUnit.SECONDS);
            d.get(10, TimeUnit.SECONDS);
            var restored = new NegotiationEngine(openStore(), agents).session(task, id);
            assertEquals(NegotiationSession.Status.OPEN, restored.status());
            assertEquals(3, restored.messages().size());
            assertTrue(restored.messages().containsAll(List.of(proposal, evidence, objection)));
            assertEquals(4, first.getEvents(task).size());
        }
    }

    private static EventStore synchronizeFirstAppend(EventStore delegate, CyclicBarrier ready) {
        return new EventStore() {
            private boolean initial = true;

            @Override
            public List<AgentEvent> getEvents(UUID taskId) {
                return delegate.getEvents(taskId);
            }

            @Override
            public void append(AgentEvent event, long expectedVersion) {
                if (initial) {
                    initial = false;
                    try {
                        ready.await(5, TimeUnit.SECONDS);
                    } catch (Exception error) {
                        throw new AssertionError(error);
                    }
                }
                delegate.append(event, expectedVersion);
            }
        };
    }

    @Test
    void recursiveProjectionMatchesReplayAndBackfillsExistingStreams() throws Exception {
        var store = openStore();
        var agents = AgentRegistry.standard();
        var workflow = new SdlcWorkflow(store, agents, 2);
        var engine = workflow.negotiations();
        var author = agents.forAction(Action.DESIGN);
        var voter = agents.forAction(Action.TEST);
        var root = UUID.randomUUID();
        var middle = UUID.randomUUID();
        var leaf = UUID.randomUUID();
        for (String task : List.of("impact-a", "impact-b")) {
            workflow.create(task, 10, 20, false);
            for (UUID id : List.of(root, middle, leaf)) {
                var negotiation = UUID.randomUUID();
                String input = id.equals(root) ? "first" : DecisionDependencyGraph.key(id.equals(middle) ? root : middle);
                var proposal = new NegotiationMessage(UUID.randomUUID(), negotiation, author.getName(), id,
                        NegotiationMessageType.PROPOSAL, "Use the decision", List.of(), 1, Instant.now());
                engine.submit(workflow.load(task), author, proposal,
                        Map.of(input, id.equals(root) ? DependencyType.SEMANTIC : DependencyType.HARD));
                engine.submit(task, voter, new NegotiationMessage(UUID.randomUUID(), negotiation, voter.getName(),
                        id, NegotiationMessageType.ACCEPTANCE, "Confirmed", List.of(), 1, Instant.now()));
                if (task.equals("impact-b")) {
                    break;
                }
            }
        }
        var graph = engine.graph("impact-a");
        assertEquals(DependencyType.SEMANTIC, graph.require(root).dependencies().getFirst().dependencyType());
        assertEquals(Set.of(root, middle, leaf), graph.findAffectedDecisions("first"));
        assertEquals(graph.findAffectedDecisions("first"), engine.impactAnalyzer("impact-a").findAffectedDecisions("first"));
        assertEquals(Set.of(root), engine.impactAnalyzer("impact-b").findAffectedDecisions("first"));

        try (var conn = postgres.getPostgresDatabase().getConnection(); var sql = conn.createStatement()) {
            sql.execute("CREATE SCHEMA impact_migration");
            sql.execute("CREATE TABLE impact_migration.agent_event AS SELECT * FROM agent_event");
            sql.execute("CREATE TABLE impact_migration.agent_stream AS SELECT * FROM agent_stream");
            sql.execute("SET search_path TO impact_migration");
            var upgraded = new PostgreSqlEventStore(conn);
            assertEquals(Set.of(root, middle, leaf), upgraded.impactAnalyzer("impact-a").findAffectedDecisions("first"));
            try (var rows = sql.executeQuery("SELECT count(*) FROM decision_dependency WHERE dependency_type='SEMANTIC'")) {
                rows.next();
                assertEquals(2, rows.getInt(1));
            }
            // Force a projection error and verify that the vote and version update roll back together.
            sql.execute("ALTER TABLE decision_dependency ADD CHECK (dependency_id <> 'second') NOT VALID");
            var worker = new SdlcWorkflow(upgraded, agents, 2);
            var id = UUID.randomUUID();
            var negotiation = UUID.randomUUID();
            worker.negotiations().submit(worker.load("impact-a"), author, new NegotiationMessage(UUID.randomUUID(),
                    negotiation, author.getName(), id, NegotiationMessageType.PROPOSAL, "Try second", List.of(), 1,
                    Instant.now()), Set.of("second"));
            var before = upgraded.getEvents("impact-a");
            var vote = new NegotiationMessage(UUID.randomUUID(), negotiation, voter.getName(), id,
                    NegotiationMessageType.ACCEPTANCE, "Reviewed", List.of(), 1, Instant.now());
            assertThrows(IllegalStateException.class, () -> worker.negotiations().submit("impact-a", voter, vote));
            assertEquals(before, upgraded.getEvents("impact-a"));
            assertEquals(before.size(), version(conn, TaskIds.from("impact-a")));
        }
    }

    @Test
    void acceptedNegotiationTracksArtifactRevisionsAcrossPostgresConnections() throws Exception {
        String task = "decision-replay";
        var store = openStore();
        var agents = AgentRegistry.standard();
        var workflow = new SdlcWorkflow(store, agents, 2);
        workflow.create(task, 90, 10, false);
        var pending = workflow.step(task);
        var objects = new LocalArtifactStore(directory.resolve("decision-artifacts"));
        var artifacts = workflow.artifacts(objects);
        artifacts.save(task, "contract", ArtifactType.DOCUMENT, "application/json",
                new ByteArrayInputStream(new byte[] { '1' }));
        var architect = agents.forAction(Action.DESIGN);
        var tester = agents.forAction(Action.TEST);
        var negotiationId = UUID.randomUUID();
        var decisionId = UUID.randomUUID();
        var proposal = new NegotiationMessage(UUID.randomUUID(), negotiationId, architect.getName(), decisionId,
                NegotiationMessageType.PROPOSAL, "Use the current contract", List.of(), 1, Instant.now());
        var vote = new NegotiationMessage(UUID.randomUUID(), negotiationId, tester.getName(), decisionId,
                NegotiationMessageType.ACCEPTANCE, "Contract verified", List.of(), 1, Instant.now());
        workflow.negotiations().submit(workflow.load(task), architect, proposal, Set.of("artifact:contract", "first"));
        var reviewer = new NegotiationEngine(openStore(), agents);
        var accepted = reviewer.submit(task, tester, vote);
        assertTrue(accepted.canReuseDecision());
        workflow.executionGuard().bind(task, Action.DEFINE_REQUIREMENT, decisionId);

        artifacts.save(task, "ui", ArtifactType.SOURCE_CODE, "text/plain", new ByteArrayInputStream(new byte[] { 'a' }));
        assertEquals(DecisionStatus.VALID, reviewer.decisionValidity(task, decisionId));
        artifacts.save(task, "contract", ArtifactType.DOCUMENT, "application/json",
                new ByteArrayInputStream(new byte[] { '2' }));
        var reopened = new SdlcWorkflow(openStore());
        var history = store.getEvents(task);
        var invalid = reopened.negotiations().session(task, negotiationId);
        assertEquals(NegotiationSession.Status.ACCEPTED, invalid.status());
        assertEquals(DecisionStatus.INVALIDATED, invalid.decisionValidity());
        assertEquals(List.of("artifact:contract"), invalid.changedResources());
        assertEquals(accepted.decisionSnapshot(), invalid.decisionSnapshot());
        assertEquals(pending.lastEvent(), reopened.load(task).lastEvent());
        assertThrows(IllegalStateException.class, () -> reopened.step(task));
        assertEquals(history, store.getEvents(task));
    }

    @Test
    void postgresReplaysLargeArtifactMetadataWithoutTheBody() throws Exception {
        var store = openStore();
        var workflow = new SdlcWorkflow(store);
        workflow.create("artifact-replay", 90, 10, false);
        var root = directory.resolve("objects");
        var artifacts = workflow.artifacts(new LocalArtifactStore(root));
        var input = directory.resolve("output.txt");
        var block = "private LLM response".repeat(4096).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (var output = Files.newOutputStream(input)) {
            for (int i = 0; i < 128; i++) {
                output.write(block);
            }
        }
        try (var source = Files.newInputStream(input)) {
            var saved = artifacts.save("artifact-replay", "response", ArtifactType.LLM_OUTPUT, "text/plain", source);
            assertEquals(10 * 1024 * 1024, saved.reference().size());
        }
        var event = store.getEvents("artifact-replay").getLast();
        assertEquals(EventType.ARTIFACT_STORED, event.type());
        assertTrue(event.payload().toString().length() < 1024);
        assertFalse(event.payload().toString().contains("private LLM response"));
        var fresh = new SdlcWorkflow(openStore());
        var restored = fresh.artifacts(new LocalArtifactStore(root));
        assertEquals(artifacts.history("artifact-replay"), restored.history("artifact-replay"));
        var output = directory.resolve("restored.txt");
        try (var destination = Files.newOutputStream(output)) {
            restored.download("artifact-replay", "response", 1, destination);
        }
        assertEquals(-1, Files.mismatch(input, output));
        assertEquals(EventType.TEST_PASSED, fresh.run("artifact-replay").lastEvent().type());
    }

    @Test
    void resumesFromEveryCommittedEventIncludingTheClassificationBoundary() throws SQLException {
        var store = openStore();
        var reader = openStore();
        record Snapshot(TaskStatus status, String agent, int retries) {}
        var snapshots = List.of(
                new Snapshot(TaskStatus.CREATED, null, 0),
                new Snapshot(TaskStatus.DEFINING_REQUIREMENTS, "Product Owner", 0),
                new Snapshot(TaskStatus.REQUIREMENTS_READY, null, 0),
                new Snapshot(TaskStatus.DESIGNING, "Architect", 0),
                new Snapshot(TaskStatus.DESIGN_READY, null, 0),
                new Snapshot(TaskStatus.RUNNING, "Developer", 0),
                new Snapshot(TaskStatus.CODE_READY, null, 0),
                new Snapshot(TaskStatus.TESTING, "Tester", 0),
                new Snapshot(TaskStatus.FAILED, "Tester", 0),
                new Snapshot(TaskStatus.FAILED, "Tester", 0),
                new Snapshot(TaskStatus.RETRY_PENDING, "Developer", 1),
                new Snapshot(TaskStatus.RUNNING, "Developer", 1),
                new Snapshot(TaskStatus.CODE_READY, null, 1),
                new Snapshot(TaskStatus.TESTING, "Tester", 1),
                new Snapshot(TaskStatus.COMPLETED, "Tester", 1));
        for (int cut = 1; cut <= snapshots.size(); cut++) {
            String task = "cut-" + cut;
            var original = new InMemoryEventStore();
            var simulation = new SdlcWorkflow(original);
            simulation.create(task, 38, 4, true);
            simulation.run(task);
            var history = original.getEvents(task);
            assertEquals(snapshots.size(), history.size());
            history.subList(0, cut).forEach(store::append);
            var resumed = new SdlcWorkflow(reader);
            var expected = snapshots.get(cut - 1);
            assertEquals(new AgentState(TaskIds.from(task), cut, expected.status(), expected.agent(), expected.retries()),
                    resumed.load(task).agentState(), "cut " + cut);
            var result = resumed.run(task);
            assertEquals(TaskStatus.COMPLETED, result.agentState().status(), "cut " + cut);
            assertEquals(42, result.sharedContext().get("actual"));
            assertEquals(1, result.agentState().retryCount());
            assertEquals(history.stream().map(SdlcWorkflowTest::step).toList(),
                    store.getEvents(task).stream().map(SdlcWorkflowTest::step).toList(), "cut " + cut);
        }
    }

    @Test
    void legacyDeveloperRetryWithoutExplicitRequestCountsOnce() {
        var store = new InMemoryEventStore();
        var id = UUID.randomUUID();
        var json = new ObjectMapper();
        store.append(new AgentEvent(UUID.randomUUID(), id, 1, EventType.TEST_FAILED, 1, Instant.now(),
                json.createObjectNode()));
        store.append(new AgentEvent(UUID.randomUUID(), id, 2, EventType.DEVELOPER_STARTED, 1, Instant.now(),
                json.createObjectNode().put("action", "REWORK").put("targetStatus", "RUNNING")));
        store.append(new AgentEvent(UUID.randomUUID(), id, 3, EventType.CODE_GENERATED, 1, Instant.now(),
                json.createObjectNode().put("action", "REWORK").put("status", "RUNNING")));
        var restored = new SdlcWorkflow(store).load(id.toString());
        assertEquals(new AgentState(id, 3, TaskStatus.CODE_READY, null, 1), restored.agentState());
    }

    private static String step(AgentEvent event) {
        return event.sequence() + " " + event.type() + " " + event.payload().path("action").asText();
    }

    @Test
    void correctImplementationDoesNotTriggerReworkAndTasksRemainIndependent() {
        var store = new InMemoryEventStore();
        var workflow = new SdlcWorkflow(store);
        workflow.create("a", -7, 25, false);
        workflow.create("b", 7, 0, true);
        assertEquals(18, workflow.run("a").sharedContext().get("actual"));
        assertEquals(TaskStatus.CREATED, workflow.load("b").agentState().status());
        assertEquals(7, workflow.run("b").sharedContext().get("actual"));
        assertEquals(0, workflow.load("b").agentState().retryCount());
        assertTrue(store.getEvents("a").stream().noneMatch(e -> EventType.FAILURE_CLASSIFIED.equals(e.type())));
        assertThrows(IllegalStateException.class, () -> workflow.create("a", 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> workflow.run("absent"));
        assertThrows(ArithmeticException.class, () -> workflow.create("overflow", Integer.MAX_VALUE, 1, false));
        assertTrue(store.getEvents("overflow").isEmpty());
    }

    @Test
    void persistentBugStopsAtTheRetryLimitAndStaysStoppedAfterReplay() throws SQLException {
        Agent faultyDeveloper = new Agent() {
            public String getName() { return "Developer"; }
            public AgentResult execute(AgentContext context) {
                return new AgentResult(TaskStatus.CODE_READY, "Always skips the second item",
                        Map.of("implementation", "FIRST_ONLY", "developerResult", context.sharedContext().get("first")));
            }
        };
        var agents = new AgentRegistry(new ProductOwnerAgent(), new ArchitectAgent(), faultyDeveloper, new TesterAgent());
        var workflow = new SdlcWorkflow(openStore(), agents, 2);
        workflow.create("task", 40, 2, false);
        var stopped = workflow.run("task");
        assertEquals(2, stopped.agentState().retryCount());
        assertEquals(TaskStatus.FAILED, stopped.agentState().status());
        assertEquals(EventType.PROPOSAL_REJECTED, stopped.lastEvent().type());
        assertEquals("Rework limit reached", stopped.lastEvent().payload().path("reason").asText());
        assertEquals(stopped, new SdlcWorkflow(openStore()).run("task"));
    }

    @Test
    void rejectsStaleAndUnauthorizedProposals() {
        var workflow = new SdlcWorkflow(new InMemoryEventStore());
        workflow.create("task", 2, 1, false);
        var state = workflow.load("task");
        var policy = new SdlcPolicyEngine(2);
        var wrongRole = new TransitionProposal(new TesterAgent(), "IMPLEMENT", TaskStatus.CODE_READY).forState(state);
        assertFalse(policy.evaluate(state, wrongRole).allowed());
        var premature = new TransitionProposal(new DeveloperAgent(), "IMPLEMENT", TaskStatus.CODE_READY).forState(state);
        assertFalse(policy.evaluate(state, premature).allowed());
        var unrequested = new TransitionProposal(new DeveloperAgent(), "REWORK", TaskStatus.CODE_READY).forState(state);
        assertFalse(policy.evaluate(state, unrequested).allowed());
        var old = new TransitionProposal(new ProductOwnerAgent(), "DEFINE_REQUIREMENT", TaskStatus.REQUIREMENTS_READY)
                .forState(state);
        assertTrue(policy.evaluate(state, old).allowed());
        assertFalse(policy.evaluate(workflow.step("task"), old).allowed());
    }

    @Test
    void ioFailureStopsTheWorkflowWithoutSchedulingDeveloperRework() {
        Agent offlineTester = new Agent() {
            public String getName() { return "Tester"; }
            public AgentResult execute(AgentContext context) {
                throw new UncheckedIOException(new IOException("Isolated test runner unavailable"));
            }
        };
        var agents = new AgentRegistry(new ProductOwnerAgent(), new ArchitectAgent(), new DeveloperAgent(), offlineTester);
        var store = new InMemoryEventStore();
        var workflow = new SdlcWorkflow(store, agents, 2);
        workflow.create("task", 40, 2, true);
        var stopped = workflow.run("task");
        assertEquals(TaskStatus.FAILED, stopped.agentState().status());
        assertEquals(0, stopped.agentState().retryCount());
        assertEquals("INFRASTRUCTURE_ERROR", stopped.lastEvent().payload().path("type").asText());
        assertEquals(stopped, workflow.run("task"));
    }

    @Test
    void insufficientOrContradictoryEvidenceDoesNotBlameTheDeveloper() {
        var classifier = new EvidenceFailureClassifier();
        var unknown = classifier.classify(new FailureContext(100, 90, List.of("Implementation returns 90")));
        assertEquals(FailureType.UNKNOWN, unknown.type());
        assertNull(unknown.recommendedAgent());
        assertEquals("Architect", classifier.classify(new FailureContext(100, 90,
                List.of("Architecture contradicts requirement"))).recommendedAgent());
        assertEquals("Product Owner", classifier.classify(new FailureContext(null, 90, List.of())).recommendedAgent());
        assertEquals("Tester", classifier.classify(new FailureContext(100, 90,
                List.of("Test contradicts requirement"))).recommendedAgent());
    }

    @Test
    void postgresRejectsStaleWritersGapsAndDuplicateEventIds() throws SQLException {
        var writer = openStore();
        var other = openStore();
        new SdlcWorkflow(writer).create("a", 10, 15, false);
        var first = other.getEvents("a").getFirst();
        assertThrows(ConcurrencyConflictException.class, () -> other.append(first));
        assertThrows(ConcurrencyConflictException.class, () -> other.append(new AgentEvent(
                UUID.randomUUID(), TaskIds.from("a"), 3, EventType.TEST_STARTED, 1, first.occurredAt(), first.payload())));
        assertThrows(IllegalStateException.class, () -> other.append(new AgentEvent(
                first.eventId(), TaskIds.from("b"), 1, EventType.TASK_CREATED, 1, first.occurredAt(), first.payload())));
        assertEquals(List.of(first), writer.getEvents("a"));
        assertTrue(writer.getEvents("b").isEmpty());
    }

    private static AgentEvent event(UUID task, long sequence, UUID eventId) {
        return new AgentEvent(eventId, task, sequence,
                sequence == 1 ? EventType.TASK_CREATED : EventType.TEST_STARTED,
                1, Instant.now(), new ObjectMapper().createObjectNode());
    }

    private static long version(Connection connection, UUID task) throws SQLException {
        try (var query = connection.prepareStatement("SELECT version FROM agent_stream WHERE task_id = ?")) {
            query.setObject(1, task);
            try (var result = query.executeQuery()) {
                return result.next() ? result.getLong(1) : -1;
            }
        }
    }

    @Test
    void failedInsertRollsBackVersionAndCreationAndLeavesTheConnectionUsable() throws SQLException {
        try (var connection = postgres.getPostgresDatabase().getConnection()) {
            var writer = new PostgreSqlEventStore(connection);
            var task = UUID.randomUUID();
            try (var create = connection.prepareStatement("INSERT INTO agent_stream (task_id) VALUES (?)")) {
                create.setObject(1, task);
                create.executeUpdate();
            }
            assertEquals(0, version(connection, task));
            var first = event(task, 1, UUID.randomUUID());
            writer.append(first, 0);
            var duplicate = event(task, 2, first.eventId());
            var failure = assertThrows(IllegalStateException.class, () -> writer.append(duplicate, 1));
            assertEquals("23505", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
            assertTrue(connection.getAutoCommit());
            assertEquals(1, version(connection, task));
            assertEquals(List.of(first), writer.getEvents(task));

            var otherTask = UUID.randomUUID();
            assertThrows(IllegalStateException.class, () -> writer.append(event(otherTask, 1, first.eventId()), 0));
            assertEquals(-1, version(connection, otherTask));
            assertThrows(IllegalArgumentException.class, () -> writer.append(event(task, 4, UUID.randomUUID()), 1));
            assertEquals(1, version(connection, task));
            writer.append(event(task, 2, UUID.randomUUID()), 1);
            assertEquals(2, version(connection, task));
        }
    }

    @Test
    void onlyOneWriterCanClaimEachExpectedVersionIncludingZero() throws Exception {
        var task = UUID.randomUUID();
        var one = openStore();
        var two = openStore();
        try (var observer = postgres.getPostgresDatabase().getConnection();
             var pool = Executors.newFixedThreadPool(2)) {
            for (long sequence = 1; sequence <= 2; sequence++) {
                var ready = new CyclicBarrier(2);
                var a = event(task, sequence, UUID.randomUUID());
                var b = event(task, sequence, UUID.randomUUID());
                var first = pool.submit(() -> tryAppend(one, a, ready));
                var second = pool.submit(() -> tryAppend(two, b, ready));
                boolean firstWon = first.get(10, TimeUnit.SECONDS);
                assertNotEquals(firstWon, second.get(10, TimeUnit.SECONDS));
                assertEquals(sequence, version(observer, task));
                var events = one.getEvents(task);
                assertEquals(sequence, events.size());
                assertEquals(firstWon ? a : b, events.getLast());
            }
        }
    }

    private static boolean tryAppend(PostgreSqlEventStore writer, AgentEvent event, CyclicBarrier ready)
            throws Exception {
        ready.await(5, TimeUnit.SECONDS);
        try {
            writer.append(event, event.sequence() - 1);
            return true;
        } catch (ConcurrencyConflictException conflict) {
            return false;
        }
    }

    @Test
    void migratesUuidEventsAndBackfillsTheVersionBeforeTheNextAppend() throws SQLException {
        try (var connection = postgres.getPostgresDatabase().getConnection();
             var sql = connection.createStatement()) {
            sql.execute("CREATE SCHEMA typed_legacy_test");
            sql.execute("SET search_path TO typed_legacy_test");
            sql.execute("""
                    CREATE TABLE agent_events AS
                    SELECT gen_random_uuid() AS event_id, '7f5dce01-ab12-478a-aa60-b59c6354cfd1'::uuid AS task_id,
                           n::bigint AS sequence, 'TASK_CREATED'::text AS event_type, 1 AS schema_version,
                           now() AS occurred_at, 123 AS submicro_nanos, '{}'::jsonb AS payload
                    FROM generate_series(1, 2) AS t(n)
                    """);
            var task = UUID.fromString("7f5dce01-ab12-478a-aa60-b59c6354cfd1");
            var writer = new PostgreSqlEventStore(connection);
            assertEquals(2, version(connection, task));
            assertEquals(2, writer.getEvents(task).size());
            writer.append(event(task, 3, UUID.randomUUID()), 2);
            var reopened = new PostgreSqlEventStore(connection);
            assertEquals(3, version(connection, task));
            assertEquals(3, reopened.getEvents(task).size());
            try (var archive = sql.executeQuery("SELECT count(*) FROM agent_events_uuid_legacy")) {
                assertTrue(archive.next());
                assertEquals(2, archive.getLong(1));
            }
        }
    }

    @Test
    void unknownSchemaIsRetainedButCannotBeReplayed() throws SQLException {
        var store = openStore();
        var taskId = UUID.randomUUID();
        var payload = new ObjectMapper().createObjectNode().put("goal", "Initial goal");
        var event = new AgentEvent(UUID.randomUUID(), taskId, 1, EventType.TASK_CREATED, 2,
                Instant.now(), payload);
        payload.put("goal", "Changed after construction");
        assertEquals("Initial goal", event.payload().path("goal").asText());
        store.append(event);
        assertEquals(event, store.getEvents(taskId).getFirst());
        var error = assertThrows(IllegalArgumentException.class, () -> new SdlcWorkflow(store).load(taskId.toString()));
        assertTrue(error.getMessage().contains("Unsupported schema version 2"));
    }

    @Test
    void migrationRollsBackOnUnknownEventAndResumesLegacyWorkWhenCorrected() throws SQLException {
        try (var connection = postgres.getPostgresDatabase().getConnection();
             var sql = connection.createStatement()) {
            sql.execute("CREATE SCHEMA legacy_test");
            sql.execute("SET search_path TO legacy_test");
            sql.execute("""
                    CREATE TABLE agent_events (
                        task_id TEXT NOT NULL, sequence BIGINT NOT NULL, event_id UUID NOT NULL UNIQUE,
                        event_type TEXT NOT NULL, occurred_at TIMESTAMPTZ NOT NULL, submicro_nanos SMALLINT NOT NULL,
                        payload JSONB NOT NULL, PRIMARY KEY(task_id, sequence)
                    )
                    """);
            sql.execute("""
                    INSERT INTO agent_events VALUES
                    ('legacy', 1, gen_random_uuid(), 'TASK_CREATED', now(), 123,
                     '{"goal":"Add","outputs":{"first":38,"second":4,"omitSecondOnFirstAttempt":true}}'),
                    ('legacy', 2, gen_random_uuid(), 'UNKNOWN_OLD_TYPE', now(), 123,
                     '{"agentName":"Product Owner","action":"DEFINE_REQUIREMENT","targetStatus":"RUNNING"}')
                    """);
            assertThrows(IllegalArgumentException.class, () -> new PostgreSqlEventStore(connection));
            assertTrue(connection.getAutoCommit());
            assertEquals(1, sql.executeUpdate("""
                    UPDATE agent_events SET event_type='ACTION_SCHEDULED' WHERE task_id='legacy' AND sequence=2
                    """));
            var store = new PostgreSqlEventStore(connection);
            var pending = store.getEvents("legacy").getLast();
            assertEquals(EventType.PRODUCT_OWNER_STARTED, pending.type());
            assertEquals(1, pending.schemaVersion());
            assertEquals(TaskIds.from("legacy"), pending.taskId());
            var result = new SdlcWorkflow(store).run("legacy");
            assertEquals(TaskStatus.COMPLETED, result.agentState().status());
            assertEquals(42, result.sharedContext().get("actual"));
            var reopened = new PostgreSqlEventStore(connection);
            assertEquals(store.getEvents("legacy"), reopened.getEvents(pending.taskId()));
            try (var old = sql.executeQuery("SELECT event_id, event_type FROM agent_events_legacy WHERE sequence=2")) {
                assertTrue(old.next());
                assertEquals(pending.eventId(), old.getObject(1, UUID.class));
                assertEquals("ACTION_SCHEDULED", old.getString(2));
            }
        }
    }

    @Test
    void postgresUsesLocalDurableCommitsAndMicrosecondPrecision() throws SQLException {
        var store = openStore();
        try (var connection = postgres.getPostgresDatabase().getConnection();
             var sql = connection.createStatement();
             var settings = sql.executeQuery("""
                     SELECT current_setting('fsync'), current_setting('synchronous_commit'),
                            current_setting('listen_addresses')
                     """)) {
            assertTrue(settings.next());
            assertEquals("on", settings.getString(1));
            assertEquals("on", settings.getString(2));
            assertEquals("127.0.0.1", settings.getString(3));
        }
        var event = new AgentEvent(UUID.randomUUID(), TaskIds.from("precision"), 1, EventType.TASK_CREATED, 1,
                Instant.parse("2026-12-12T10:15:30.999999999Z"),
                new ObjectMapper().valueToTree(Map.of("outputs", Map.of("first", 90, "second", 10), "allowed", true)));
        assertEquals(Instant.parse("2026-12-12T10:15:30.999999Z"), event.occurredAt());
        store.append(event);
        assertEquals(List.of(event), openStore().getEvents("precision"));
    }
}
