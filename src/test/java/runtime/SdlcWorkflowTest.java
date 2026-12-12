package runtime;

import agents.AgentRegistry;
import agents.ArchitectAgent;
import agents.DeveloperAgent;
import agents.ProductOwnerAgent;
import agents.TesterAgent;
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
import execution.SdlcScheduler;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
        return new PostgreSqlEventStore(connection);
    }

    @AfterEach
    void closeConnections() throws SQLException {
        for (var connection : connections) {
            connection.close();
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
