package execution;

import agents.AgentRegistry;
import agents.ArchitectAgent;
import agents.DeveloperAgent;
import agents.ProductOwnerAgent;
import agents.TesterAgent;
import domain.Action;
import domain.AgentContext;
import domain.AgentResult;
import domain.TaskStatus;
import domain.TransitionProposal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import runtime.SdlcWorkflow;
import state.InMemoryEventStore;
import state.StateManager;

import static execution.ExecutionStatus.*;
import static execution.ReconciliationService.Outcome.APPLIED;
import static execution.ReconciliationService.Outcome.NOT_APPLIED;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionCoordinatorTest {
    private Instant now = Instant.parse("2026-12-12T12:00:00Z");
    private final InMemoryEventStore store = new InMemoryEventStore(new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
        public Instant instant() { return now; }
    });
    private final StateManager states = new StateManager(store);
    private final ExecutionCoordinator coordinator = new ExecutionCoordinator(states, Duration.ofSeconds(10));
    private static final String TASK = "claim";
    private final Action action = Action.DEFINE_REQUIREMENT;
    private final ProductOwnerAgent local = new ProductOwnerAgent();

    private ExternalAgent remote(BiFunction<AgentContext, ExecutionPrecondition, AgentResult> operation) {
        return remote(true, operation);
    }

    private ExternalAgent remote(boolean cancellable, BiFunction<AgentContext, ExecutionPrecondition, AgentResult> operation) {
        return new ExternalAgent() {
            public boolean supportsSafeCancellation(Action action) { return cancellable; }
            public String getName() { return action.role(); }
            public AgentResult execute(AgentContext context, ExecutionPrecondition condition) {
                return operation.apply(context, condition);
            }
        };
    }

    private SdlcWorkflow workflow(ExternalAgent external) {
        return new SdlcWorkflow(store, new AgentRegistry(external, new ArchitectAgent(),
                new DeveloperAgent(), new TesterAgent()), 2, Duration.ofSeconds(10));
    }

    @Test
    void leaseTransferFencesOriginalWorkerAndKeepsLogicalKey() {
        var workflow = new SdlcWorkflow(store);
        workflow.create(TASK, 90, 10, false);
        var pending = workflow.step(TASK);
        var first = coordinator.start(coordinator.reserve(pending, action, local));
        assertThrows(IllegalStateException.class, () -> coordinator.reserve(pending, action, local));
        now = now.plusSeconds(10);
        var second = coordinator.start(coordinator.reserve(pending, action, local));
        assertTrue(second.fencingToken() > first.fencingToken());
        assertEquals(first.idempotencyKey(), second.idempotencyKey());
        assertNotEquals(first.reservationId(), second.reservationId());
        var result = AgentExecutor.direct(pending, first.executionId().toString()).execute(pending.agentState(),
                new TransitionProposal(local, action.name(), action.target()).forState(pending));
        assertThrows(IllegalStateException.class, () -> coordinator.finish(first, pending, result));
        assertEquals(pending, workflow.load(TASK));
        coordinator.finish(second, pending, result);
        assertEquals(SUCCEEDED, coordinator.reservation(first.executionId()).status());
        assertEquals(3, store.getEvents(TASK).size());
    }

    @Test
    void changeBetweenReservationAndDispatchCancelsTheClaimBeforeToolUse() {
        var adapter = remote((ctx, condition) -> fail("Stale worker called the tool"));
        var worker = workflow(adapter);
        worker.create(TASK, 90, 10, false);
        var pending = worker.step(TASK);
        var reserved = coordinator.reserve(pending, action, adapter);
        states.updateResources(pending, Map.of("second", 20));
        assertThrows(state.ConcurrencyConflictException.class, () -> coordinator.start(reserved));
        assertEquals(RELEASED, coordinator.reservation(reserved.executionId()).status());
        var fresh = coordinator.reserve(worker.load(TASK), action, adapter);
        assertTrue(fresh.fencingToken() > reserved.fencingToken());
        assertThrows(IllegalStateException.class, () -> coordinator.start(reserved));
        assertEquals(fresh, coordinator.reservation(fresh.executionId()));
    }

    @Test
    void timeoutIsReconciledAcrossRestartWithoutDispatchingTwice() {
        var calls = new AtomicInteger();
        var remote = remote((ctx, condition) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("Response lost");
        });
        var original = workflow(remote);
        original.create(TASK, 90, 10, false);
        var execution = original.step(TASK).lastEvent().eventId();
        assertThrows(IllegalStateException.class, () -> original.step(TASK));
        assertEquals(UNKNOWN, coordinator.reservation(execution).status());
        var restarted = workflow(remote);
        assertThrows(IllegalStateException.class, () -> restarted.run(TASK));
        var receipt = new AgentResult(TaskStatus.REQUIREMENTS_READY, "Recorded", Map.of("expected", 100));
        var completed = restarted.executions().reconcile(execution, reservation ->
                new ReconciliationService.Observation(APPLIED, receipt));
        assertEquals(SUCCEEDED, completed.status());
        assertEquals(100, restarted.load(TASK).sharedContext().get("expected"));
        assertEquals(1, calls.get());
        assertThrows(IllegalStateException.class, () -> coordinator.reconcile(execution, ignored -> fail()));
    }

    @Test
    void expiredExternalOwnershipRequiresProofBeforeNewDispatch() {
        var last = new AtomicReference<ExecutionPrecondition>();
        var remote = remote((ctx, condition) -> {
            last.set(condition);
            return local.execute(ctx);
        });
        var workflow = workflow(remote);
        workflow.create(TASK, 90, 10, false);
        var pending = workflow.step(TASK);
        var lost = coordinator.start(coordinator.reserve(pending, action, remote));
        now = now.plusSeconds(11);
        assertThrows(IllegalStateException.class, () -> workflow.step(TASK));
        assertNull(last.get());
        var execution = lost.executionId();
        assertEquals(RECONCILIATION_REQUIRED, coordinator.reservation(execution).status());
        coordinator.reconcile(execution, ignored -> new ReconciliationService.Observation(NOT_APPLIED, null));
        workflow.step(TASK);
        assertEquals(lost.idempotencyKey(), last.get().idempotencyKey());
        assertTrue(last.get().fencingToken() > lost.fencingToken());
    }

    @Test
    void resumedProjectRejectsReservationFromBeforeTheSuspension() {
        var flow = new SdlcWorkflow(store);
        flow.create(TASK, 90, 10, false);
        var project = java.util.UUID.randomUUID();
        var workflow = java.util.UUID.randomUUID();
        var control = flow.recovery(project);
        control.write(project, j -> {
            var h = new recovery.Hierarchy(j);
            h.create(project, recovery.Hierarchy.Scope.PROJECT, null, "Store");
            h.create(workflow, recovery.Hierarchy.Scope.WORKFLOW, project, "Orders");
            return workflow;
        });
        control.attach(workflow, TASK);
        var state = flow.step(TASK);
        var stale = coordinator.reserve(state, action, local);
        control.write(project, j -> {
            var h = new recovery.Hierarchy(j);
            h.suspend(project, workflow);
            h.approve(project, workflow, "operator", "verified");
            return workflow;
        });
        assertThrows(IllegalStateException.class, () -> coordinator.start(stale));
        assertEquals(RELEASED, coordinator.reservation(stale.executionId()).status());
        flow.step(TASK);
        assertEquals(SUCCEEDED, coordinator.reservation(stale.executionId()).status());
    }

    @Test
    void stopRevokesReservationBeforeStart() {
        var flow = new SdlcWorkflow(store);
        flow.create(TASK, 90, 10, false);
        var claim = coordinator.reserve(flow.step(TASK), action, local);
        assertEquals(StopOutcome.CANCELLED, coordinator.stop(claim.executionId(), c -> fail(), c -> fail()));
        assertThrows(IllegalStateException.class, () -> coordinator.start(claim));
    }

    @Test
    void reversibleStopRequiresDestinationProof() {
        var adapter = remote((ctx, condition) -> fail());
        var flow = workflow(adapter);
        flow.create(TASK, 90, 10, false);
        var claim = coordinator.start(coordinator.reserve(flow.step(TASK), action, adapter));
        assertEquals(StopOutcome.CANCELLED, coordinator.stop(claim.executionId(), c -> {
            assertEquals(claim.precondition(), c.precondition());
            return new ReconciliationService.Observation(NOT_APPLIED, null);
        }, c -> fail()));
        assertEquals(ABORTED, coordinator.reservation(claim.executionId()).status());
        assertEquals(StopOutcome.CANCELLED, coordinator.stop(claim.executionId(), c -> fail(), c -> fail()));
    }

    @Test
    void irreversibleCallFinishesAndCompletedEffectIsRevalidated() {
        var flow = workflow(remote(false, (ctx, condition) -> {
            assertEquals(StopOutcome.AWAIT_COMPLETION, coordinator.stop(java.util.UUID.fromString(ctx.executionId()),
                    c -> fail(), c -> fail()));
            assertThrows(IllegalStateException.class, () -> coordinator.reconcile(
                    java.util.UUID.fromString(ctx.executionId()), c -> fail()));
            return local.execute(ctx);
        }));
        flow.create(TASK, 90, 10, false);
        var id = flow.step(TASK).lastEvent().eventId();
        flow.step(TASK);
        assertEquals(SUCCEEDED, coordinator.reservation(id).status());
        assertEquals(CancellationStatus.TOO_LATE, coordinator.reservation(id).cancellationStatus());
        assertEquals(StopOutcome.VALID, coordinator.stop(id, c -> fail(), c -> fail()));
        states.updateResources(states.load(TASK), Map.of("first", 91));
        assertEquals(StopOutcome.REVIEW_EFFECT, coordinator.revalidate(id));
        assertEquals(CompensationStatus.NONE, coordinator.reservation(id).compensation().status());
    }

    @Test
    void localRevalidationChecksRecordedDependencies() {
        var flow = new SdlcWorkflow(store);
        flow.create(TASK, 90, 10, false);
        var id = flow.step(TASK).lastEvent().eventId();
        flow.step(TASK);
        states.updateResources(states.load(TASK), Map.of("unrelated", 1));
        assertEquals(StopOutcome.VALID, coordinator.revalidate(id));
        states.updateResources(states.load(TASK), Map.of("second", 12));
        assertEquals(StopOutcome.INVALID, coordinator.stop(id, c -> fail(), c -> fail()));
    }

    @Test
    void unknownOutcomeUsesLookupEvenIfTheAdapterSupportsCancellation() {
        var flow = workflow(remote((ctx, condition) -> { throw new IllegalStateException("Timeout"); }));
        flow.create(TASK, 90, 10, false);
        var id = flow.step(TASK).lastEvent().eventId();
        assertThrows(IllegalStateException.class, () -> flow.step(TASK));
        assertEquals(UNKNOWN, coordinator.reservation(id).status());
        assertEquals(StopOutcome.CANCELLED, coordinator.stop(id, c -> fail(),
                c -> new ReconciliationService.Observation(NOT_APPLIED, null)));
    }

    @Test
    void expiredIrreversibleCallRequiresRecovery() {
        var adapter = remote(false, (ctx, condition) -> fail());
        var flow = workflow(adapter);
        flow.create(TASK, 90, 10, false);
        var claim = coordinator.start(coordinator.reserve(flow.step(TASK), action, adapter));
        now = now.plusSeconds(11);
        assertEquals(StopOutcome.RECONCILE, coordinator.stop(claim.executionId(), c -> fail(),
                c -> new ReconciliationService.Observation(ReconciliationService.Outcome.UNKNOWN, null)));
        assertEquals(StopOutcome.CANCELLED, coordinator.stop(claim.executionId(), c -> fail(),
                c -> new ReconciliationService.Observation(NOT_APPLIED, null)));
    }

    @Test
    void cancellationBeforeReservationSurvivesRestartAndPreventsDispatch() {
        var adapter = remote((ctx, condition) -> fail("Cancelled before dispatch"));
        var flow = workflow(adapter);
        flow.create(TASK, 90, 10, false);
        var pending = flow.step(TASK);
        var cancelled = flow.cancelPending(TASK);
        assertEquals(CancellationStatus.CONFIRMED, cancelled.cancellationStatus());
        assertEquals(ABORTED, cancelled.status());
        assertEquals(cancelled, workflow(adapter).cancelPending(TASK));
        assertThrows(IllegalStateException.class, () -> workflow(adapter).step(TASK));
        assertEquals(pending, flow.load(TASK));
        assertThrows(IllegalStateException.class, () -> coordinator.requestCompensation(cancelled.executionId()));
    }

    @Test
    void remoteCancellationWaitsForDefinitiveEvidence() {
        var adapter = remote((ctx, condition) -> { throw new IllegalStateException("No receipt"); });
        var flow = workflow(adapter);
        flow.create(TASK, 90, 10, false);
        var id = flow.step(TASK).lastEvent().eventId();
        assertThrows(IllegalStateException.class, () -> flow.step(TASK));
        var requested = coordinator.requestCancellation(id);
        assertEquals(UNKNOWN, requested.status());
        assertEquals(CancellationStatus.REQUESTED, requested.cancellationStatus());
        assertEquals(requested, coordinator.requestCancellation(id));
        assertThrows(IllegalStateException.class, () -> coordinator.requestCompensation(id));
        var unsure = coordinator.reconcile(id, claim ->
                new ReconciliationService.Observation(ReconciliationService.Outcome.UNKNOWN, null));
        assertEquals(CancellationStatus.REQUESTED, unsure.cancellationStatus());
        var stopped = coordinator.reconcile(id, claim -> new ReconciliationService.Observation(NOT_APPLIED, null));
        assertEquals(CancellationStatus.CONFIRMED, stopped.cancellationStatus());
        assertEquals(ABORTED, stopped.status());
        assertEquals(CompensationStatus.NONE, stopped.compensation().status());
        assertThrows(IllegalStateException.class, () -> flow.step(TASK));
    }

    @Test
    void timeoutDuringCancellationPreservesBothStates() {
        var flow = workflow(remote((ctx, condition) -> {
            coordinator.requestCancellation(java.util.UUID.fromString(ctx.executionId()));
            throw new IllegalStateException("Timeout");
        }));
        flow.create(TASK, 90, 10, false);
        var id = flow.step(TASK).lastEvent().eventId();
        assertThrows(IllegalStateException.class, () -> flow.step(TASK));
        var receipt = coordinator.reservation(id);
        assertEquals(UNKNOWN, receipt.status());
        assertEquals(CancellationStatus.REQUESTED, receipt.cancellationStatus());
        assertEquals(CompensationStatus.NONE, receipt.compensation().status());
    }

    @Test
    void remoteSuccessThatBeatsCancellationDoesNotAutomaticallyUndo() {
        var adapter = remote((ctx, condition) -> {
            var request = coordinator.requestCancellation(java.util.UUID.fromString(ctx.executionId()));
            assertEquals(RUNNING, request.status());
            assertEquals(CancellationStatus.REQUESTED, request.cancellationStatus());
            return local.execute(ctx);
        });
        var flow = workflow(adapter);
        flow.create(TASK, 90, 10, false);
        var pending = flow.step(TASK);
        assertThrows(IllegalStateException.class, () -> flow.step(TASK));
        var current = coordinator.reservation(pending.lastEvent().eventId());
        assertEquals(APPLIED_UNCOMMITTED, current.status());
        assertEquals(CancellationStatus.TOO_LATE, current.cancellationStatus());
        assertEquals(CompensationStatus.NONE, current.compensation().status());
        assertEquals(pending, flow.load(TASK));
    }

    @Test
    void cancellationWhileCompensatingDoesNotLoseTheUndoReceipt() {
        var flow = workflow(remote((ctx, condition) -> local.execute(ctx)));
        flow.create(TASK, 90, 10, false);
        var execution = flow.step(TASK).lastEvent().eventId();
        flow.step(TASK);
        var original = coordinator.reservation(execution);
        coordinator.requestCompensation(execution);
        var completed = coordinator.compensate(execution, (claim, key) -> {
            assertEquals(CompensationStatus.RUNNING, claim.compensation().status());
            coordinator.requestCancellation(execution);
            assertThrows(IllegalStateException.class, () -> coordinator.compensate(execution, (c, k) -> fail()));
        });
        assertEquals(SUCCEEDED, completed.status());
        assertEquals(CancellationStatus.TOO_LATE, completed.cancellationStatus());
        assertEquals(CompensationStatus.COMPENSATED, completed.compensation().status());
        assertEquals(original.reservationId(), completed.reservationId());
        assertEquals(original.precondition(), completed.precondition());
        assertEquals(completed, coordinator.requestCompensation(execution));
        assertThrows(IllegalStateException.class, () -> coordinator.compensate(execution, (c, k) -> fail()));
    }

    @Test
    void staleExternalSuccessDoesNotStartCompensationWithoutARequest() {
        var workflow = workflow(remote((ctx, condition) -> {
            states.updateResources(states.load(TASK), Map.of("first", 91));
            return local.execute(ctx);
        }));
        workflow.create(TASK, 90, 10, false);
        var pending = workflow.step(TASK);
        var execution = pending.lastEvent().eventId();
        assertThrows(IllegalStateException.class, () -> workflow.step(TASK));
        var stale = coordinator.reservation(execution);
        assertEquals(APPLIED_UNCOMMITTED, stale.status());
        assertEquals(CancellationStatus.NONE, stale.cancellationStatus());
        assertEquals(CompensationStatus.NONE, stale.compensation().status());
        assertThrows(IllegalStateException.class, () -> coordinator.compensate(execution, (c, k) -> fail()));
        assertEquals(CompensationStatus.REQUIRED, coordinator.requestCompensation(execution).compensation().status());
        assertEquals(pending.lastEvent(), workflow.load(TASK).lastEvent());
        var key = new AtomicReference<IdempotencyKey>();
        assertThrows(IllegalStateException.class, () -> coordinator.compensate(execution, (claim, undo) -> {
            key.set(undo);
            throw new IllegalStateException("Lost compensation receipt");
        }));
        assertEquals(CompensationStatus.FAILED, coordinator.reservation(execution).compensation().status());
        var done = coordinator.compensate(execution, (claim, undo) -> assertEquals(key.get(), undo));
        assertEquals(APPLIED_UNCOMMITTED, done.status());
        assertEquals(CompensationStatus.COMPENSATED, done.compensation().status());
        assertEquals(stale.precondition(), done.precondition());
        assertTrue(done.compensation().fencingToken() > stale.fencingToken());
        assertNotEquals(stale.idempotencyKey(), key.get().value());
        assertThrows(IllegalStateException.class, () -> workflow.step(TASK));
    }
}
