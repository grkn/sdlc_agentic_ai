package execution;

import decision.AgentDecision;
import decision.DecisionDependency;
import decision.DecisionStatus;
import decision.ExecutionGuard;
import decision.RevalidationEngine;
import domain.Action;
import domain.Agent;
import domain.AgentContext;
import domain.AgentEvent;
import domain.AgentResult;
import domain.AgentRuntimeState;
import domain.TaskStatus;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.UUID;
import state.ConcurrencyConflictException;
import state.StateManager;

import static execution.ExecutionStatus.*;

/** One durable logical execution per scheduling event. Remote I/O always runs outside database locks. */
public final class ExecutionCoordinator {
    private final StateManager states;
    private final Duration lease;

    public ExecutionCoordinator(StateManager states, Duration lease) {
        this.states = states;
        if (!lease.isPositive()) throw new IllegalArgumentException("Lease must be positive");
        this.lease = lease;
    }

    private ExecutionReservationStore store() {
        if (states.eventStore() instanceof ExecutionReservationStore reservations) return reservations;
        throw new IllegalStateException("Execution requires an atomic reservation store");
    }

    public ExecutionReservation reservation(UUID executionId) {
        return store().reservation(executionId).orElseThrow(() -> new IllegalArgumentException("Unknown execution"));
    }

    private record Binding(AgentDecision decision, Map<UUID, Long> versions, List<DecisionDependency> dependencies) {}

    private static Binding binding(UUID task, List<AgentEvent> events, Action action) {
        var roots = ExecutionGuard.bindings(events, action);
        if (roots.isEmpty()) return new Binding(null, Map.of(), List.of());
        var versions = new HashMap<UUID, Long>();
        var review = RevalidationEngine.replay(task, events);
        for (var root : roots) {
            review.requireValid(root);
            versions.put(root, review.graph().require(root).reference().version());
        }
        var dependencies = new ArrayList<DecisionDependency>();
        var pending = new ArrayDeque<UUID>();
        var visited = new HashSet<UUID>();
        pending.addAll(roots);
        while (!pending.isEmpty()) {
            var next = pending.remove();
            if (!visited.add(next)) continue;
            var node = review.graph().require(next);
            dependencies.addAll(node.dependencies());
            pending.addAll(node.parents());
        }
        return new Binding(review.graph().require(roots.getFirst()), versions, dependencies);
    }

    ExecutionReservation reserve(AgentRuntimeState state, Action action, Agent agent) {
        var task = state.taskId();
        var execution = state.lastEvent().eventId();
        var events = states.eventStore().getEvents(task);
        var latest = StateManager.replay(task, events);
        var binding = binding(task, events, action);
        var decision = binding.decision();
        boolean external = agent instanceof ExternalAgent;
        var characteristics = agent.characteristics(action);
        boolean cancellable = characteristics.supportsCancellation();
        if (!execution.equals(latest.lastEvent().eventId())
                || ((external || decision != null) && !state.equals(latest))) {
            throw new ConcurrencyConflictException(task, state.agentState().version());
        }
        long version = latest.agentState().version();
        var claim = store().transition(task, execution, version, null, (old, now, token) -> {
            if (old != null) {
                if (old.cancellationStatus() != CancellationStatus.NONE) {
                    throw new IllegalStateException("Execution cancellation: " + old.cancellationStatus());
                }
                boolean expired = !now.isBefore(old.expiresAt());
                if (old.status() == RUNNING && expired && old.external()) {
                    return old.withStatus(RECONCILIATION_REQUIRED);
                }
                if (old.status() != RELEASED && old.status() != EXPIRED
                        && !(expired && (old.status() == RESERVED || old.status() == RUNNING))) {
                    throw new IllegalStateException("Execution unavailable: " + old.status());
                }
                if (old.external() != external) throw new IllegalStateException("Execution mode changed");
            }
            return new ExecutionReservation(UUID.randomUUID(), task, execution,
                    decision == null ? null : decision.decisionId(), decision == null ? 0 : decision.reference().version(),
                    token.value(), IdempotencyKey.forExecution(task, execution).value(), agent.getName(),
                    RESERVED, now, now.plus(lease), action, version, external, cancellable,
                    binding.dependencies(), CancellationStatus.NONE, Compensation.NONE, null, binding.versions(), characteristics);
        });
        if (claim.status() != RESERVED) throw new IllegalStateException("Reconciliation required");
        return claim;
    }

    ExecutionReservation start(ExecutionReservation claim) {
        if (claim.status() != RESERVED) throw new IllegalStateException("Reservation required");
        try {
            return transition(claim, claim.stateVersion(), null, RUNNING, true);
        } catch (IllegalStateException failure) {
            abandon(claim, RELEASED, failure);
            throw failure;
        }
    }

    private ExecutionReservation transition(ExecutionReservation claim, Long version, AgentEvent result,
                                             ExecutionStatus next, boolean requireLive) {
        return store().transition(claim.taskId(), claim.executionId(), version, result, (current, now, token) -> {
            boolean finishing = result != null && !claim.safelyCancellable();
            boolean cancelledDuringCall = (next == UNKNOWN || finishing) && claim.external()
                    && claim.withCancellation(CancellationStatus.REQUESTED).equals(current);
            if ((!claim.equals(current) && !cancelledDuringCall) || (requireLive && !now.isBefore(current.expiresAt()))) {
                throw new IllegalStateException("Lost or expired execution reservation");
            }
            var updated = current.withStatus(next);
            return finishing && current.cancellationStatus() == CancellationStatus.REQUESTED
                    ? updated.withCancellation(CancellationStatus.TOO_LATE) : updated;
        });
    }

    void abandon(ExecutionReservation claim, ExecutionStatus status, RuntimeException original) {
        try {
            transition(claim, null, null, status, false);
        } catch (RuntimeException failure) {
            original.addSuppressed(failure);
        }
    }

    private boolean valid(ExecutionReservation claim, List<AgentEvent> events) {
        var latest = StateManager.replay(claim.taskId(), events);
        if (!claim.executionId().equals(latest.lastEvent().eventId())) return false;
        if (states.eventStore() instanceof recovery.RecoveryStore ledger) {
            try {
                if (!Objects.equals(claim.guard(), recovery.Hierarchy.guard(ledger, claim.taskId()))) return false;
            } catch (IllegalStateException suspended) {
                return false;
            }
        }
        if (!decisionValid(claim, events)) return false;
        if (!claim.external()) return true;
        var original = StateManager.replay(claim.taskId(), events.subList(0, Math.toIntExact(claim.stateVersion())));
        return original.resources().equals(latest.resources());
    }

    private boolean decisionValid(ExecutionReservation claim, List<AgentEvent> events) {
        var ids = ExecutionGuard.bindings(events, claim.action());
        if (!claim.decisionVersions().keySet().equals(Set.copyOf(ids))) return false;
        if (ids.isEmpty()) return true;
        var review = RevalidationEngine.replay(claim.taskId(), events);
        return ids.stream().allMatch(id -> review.result().validity().get(id) == DecisionStatus.VALID
                && review.graph().require(id).reference().version() == claim.decisionVersions().get(id));
    }

    void checkRetry(ExecutionReservation claim, AgentRuntimeState state) {
        var events = states.eventStore().getEvents(claim.taskId());
        if (!valid(claim, events)) throw new IllegalStateException("Execution precondition changed");
        transition(claim, state.agentState().version(), null, RUNNING, true);
    }

    void finish(ExecutionReservation claim, AgentRuntimeState state, AgentEvent result) {
        if (claim.external() || claim.status() != RUNNING || !claim.taskId().equals(state.taskId())
                || !claim.executionId().equals(state.lastEvent().eventId())
                || !claim.executionId().toString().equals(result.payload().path("executionId").asText())) {
            throw new IllegalStateException("Result does not belong to the running reservation");
        }
        states.validate(state.agentState(), result);
        var status = result.payload().path("status").asText().equals(TaskStatus.FAILED.name()) ? FAILED : SUCCEEDED;
        transition(claim, state.agentState().version(), result, status, true);
    }

    void dispatch(ExecutionReservation claim, AgentRuntimeState state, ExternalAgent adapter) {
        // No tool call has occurred yet. A lost race here can safely release the reservation.
        try {
            transition(claim, claim.stateVersion(), null, RUNNING, true);
        } catch (RuntimeException failure) {
            try {
                store().transition(claim.taskId(), claim.executionId(), null, null, (current, now, token) -> {
                    if (claim.equals(current)) return current.withStatus(RELEASED);
                    if (claim.withCancellation(CancellationStatus.REQUESTED).equals(current)) {
                        return current.withStatus(ABORTED).withCancellation(CancellationStatus.CONFIRMED);
                    }
                    return current;
                });
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        var inputs = new HashMap<>(state.sharedContext());
        inputs.put("action", claim.action().name());
        inputs.put("targetStatus", claim.action().target());
        var context = new AgentContext(claim.taskId().toString(), claim.executionId().toString(),
                state.agentState().version(), Map.copyOf(inputs));
        ExecutionReservation completed;
        try {
            var result = adapter.execute(context, claim.precondition());
            var current = reservation(claim.executionId());
            var receipt = claim.withCancellation(CancellationStatus.REQUESTED).equals(current) ? current : claim;
            completed = publishExternal(receipt, result);
        } catch (RuntimeException uncertain) {
            abandon(claim, UNKNOWN, uncertain);
            throw uncertain;
        }
        if (completed.status() == APPLIED_UNCOMMITTED) {
            throw new IllegalStateException("External effect confirmed without workflow publication. Review compensation.");
        }
    }

    private ExecutionReservation publishExternal(ExecutionReservation claim, AgentResult result) {
        var events = states.eventStore().getEvents(claim.taskId());
        var state = StateManager.replay(claim.taskId(), events);
        long version = state.agentState().version();
        if (!valid(claim, events) || (claim.safelyCancellable() && claim.cancellationStatus() == CancellationStatus.REQUESTED)) {
            return store().transition(claim.taskId(), claim.executionId(), version, null, (current, now, token) -> {
                if (!claim.equals(current)) throw new IllegalStateException("Execution ownership changed");
                var applied = current.withStatus(APPLIED_UNCOMMITTED);
                return current.cancellationStatus() == CancellationStatus.REQUESTED
                        ? applied.withCancellation(CancellationStatus.TOO_LATE) : applied;
            });
        }
        var event = AgentEvent.create(state.agentState(), claim.action().result(result.status()), Map.of(
                "agentName", claim.ownerAgentId(), "action", claim.action().name(),
                "executionId", claim.executionId().toString(), "fencingToken", claim.fencingToken(),
                "idempotencyKey", claim.idempotencyKey(), "status", result.status().name(),
                "detail", Objects.toString(result.detail(), ""), "outputs", result.outputs()));
        states.validate(state.agentState(), event);
        return transition(claim, version, event, result.status() == TaskStatus.FAILED ? FAILED : SUCCEEDED,
                claim.status() == RUNNING);
    }

    public void cancelUnreserved(AgentRuntimeState state) {
        var pending = state.lastEvent();
        if (!pending.type().startsAction()) throw new IllegalStateException("Not a pending execution");
        var action = Action.valueOf(pending.payload().required("action").asText());
        abortBeforeDispatch(state, action, action.role(), false);
    }

    ExecutionReservation cancelPending(AgentRuntimeState state, Agent agent, Action action) {
        return abortBeforeDispatch(state, action, agent.getName(), agent instanceof ExternalAgent);
    }

    private ExecutionReservation abortBeforeDispatch(AgentRuntimeState state, Action action, String role, boolean external) {
        var task = state.taskId();
        var execution = state.lastEvent().eventId();
        long version = state.agentState().version();
        return store().transition(task, execution, version, null, (current, now, token) -> {
            if (current != null) return ExecutionCancellation.request(current, now);
            return new ExecutionReservation(UUID.randomUUID(), task, execution, null, 0, token.value(),
                    IdempotencyKey.forExecution(task, execution).value(), role, ABORTED, now, now,
                    action, version, external, false, List.of(), CancellationStatus.CONFIRMED,
                    Compensation.NONE, null, Map.of(), null);
        });
    }

    /** Request cancellation independently of decision validity and compensation. */
    public ExecutionReservation requestCancellation(UUID execution) {
        var current = reservation(execution);
        return store().transition(current.taskId(), execution, null, null,
                (old, now, token) -> ExecutionCancellation.request(old, now));
    }

    /** Request a stop and follow the strategy for the observed lifecycle stage. */
    public StopOutcome stop(UUID execution, SafeCancellation cancellation, ReconciliationService recovery) {
        var receipt = requestCancellation(execution);
        return switch (receipt.status()) {
            case ABORTED -> StopOutcome.CANCELLED;
            case RUNNING -> {
                if (!receipt.safelyCancellable()) yield StopOutcome.AWAIT_COMPLETION;
                var observation = cancellation.cancel(receipt);
                // Apply evidence only to the exact attempt that received the cancellation.
                var latest = store().transition(receipt.taskId(), execution, null, null, (old, now, token) -> {
                    if (!receipt.equals(old)) return old;
                    return switch (observation.outcome()) {
                        case UNKNOWN -> old;
                        case NOT_APPLIED -> old.withStatus(ABORTED).withCancellation(CancellationStatus.CONFIRMED);
                        case APPLIED -> old.withStatus(APPLIED_UNCOMMITTED).withCancellation(CancellationStatus.TOO_LATE);
                    };
                });
                yield latest.status() == RUNNING ? StopOutcome.RECONCILE : review(latest);
            }
            case UNKNOWN, RECONCILIATION_REQUIRED -> review(reconcile(execution, recovery));
            default -> review(receipt);
        };
    }

    public StopOutcome revalidate(UUID execution) {
        return review(reservation(execution));
    }

    private StopOutcome review(ExecutionReservation receipt) {
        if (receipt.compensation().status() == CompensationStatus.COMPENSATED) return StopOutcome.COMPENSATED;
        return switch (receipt.status()) {
            case ABORTED -> StopOutcome.CANCELLED;
            case UNKNOWN, RECONCILIATION_REQUIRED -> StopOutcome.RECONCILE;
            case APPLIED_UNCOMMITTED -> StopOutcome.REVIEW_EFFECT;
            case SUCCEEDED, FAILED -> {
                var events = states.eventStore().getEvents(receipt.taskId());
                if (decisionValid(receipt, events) && inputsValid(receipt, events)) yield StopOutcome.VALID;
                yield receipt.external() && receipt.status() == SUCCEEDED
                        ? StopOutcome.REVIEW_EFFECT : StopOutcome.INVALID;
            }
            default -> throw new IllegalStateException("Execution has no final outcome");
        };
    }

    private boolean inputsValid(ExecutionReservation receipt, List<AgentEvent> events) {
        var result = events.stream().filter(event -> receipt.executionId().toString()
                .equals(event.payload().path("executionId").asText())).findFirst().orElseThrow();
        var latest = StateManager.replay(receipt.taskId(), events);
        var snapshot = context.ContextManager.readSnapshot(result);
        if (snapshot.isPresent()) return context.ContextManager.changedResources(snapshot.get(), latest).isEmpty();
        // Without a read set, check every original input, accounting for the action's own writes.
        var before = StateManager.replay(receipt.taskId(), events.subList(0, Math.toIntExact(receipt.stateVersion())));
        var after = StateManager.replay(receipt.taskId(), events.subList(0, Math.toIntExact(result.sequence())));
        return before.resources().keySet().stream().allMatch(key ->
                Objects.equals(after.resources().get(key), latest.resources().get(key)));
    }

    public ExecutionReservation reconcile(UUID execution, ReconciliationService service) {
        var current = reservation(execution);
        if (!current.external()) throw new IllegalStateException("Expected an external execution");
        var claim = store().transition(current.taskId(), execution, null, null, (old, now, token) -> {
            if (!current.equals(old) || !(old.status() == UNKNOWN || old.status() == RECONCILIATION_REQUIRED
                    || (old.status() == RUNNING && (!now.isBefore(old.expiresAt())
                    || (old.safelyCancellable() && old.cancellationStatus() == CancellationStatus.REQUESTED))))) {
                throw new IllegalStateException("Execution is not awaiting reconciliation");
            }
            return old.withStatus(RECONCILIATION_REQUIRED);
        });
        var observation = service.inspect(claim);
        return switch (observation.outcome()) {
            case UNKNOWN -> claim;
            case NOT_APPLIED -> store().transition(claim.taskId(), execution, null, null, (old, now, token) -> {
                if (!claim.equals(old)) throw new IllegalStateException("Execution ownership changed");
                return old.cancellationStatus() == CancellationStatus.REQUESTED
                        ? old.withStatus(ABORTED).withCancellation(CancellationStatus.CONFIRMED)
                        : old.withStatus(EXPIRED);
            });
            case APPLIED -> publishExternal(claim, observation.result());
        };
    }

    public ExecutionReservation requestCompensation(UUID execution) {
        return new CompensationCoordinator(store(), lease).request(reservation(execution));
    }

    public ExecutionReservation compensate(UUID execution, CompensationHandler handler) {
        return new CompensationCoordinator(store(), lease).run(reservation(execution), handler);
    }
}
