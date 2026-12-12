package state;

import artifact.Artifact;
import context.ContextManager;
import decision.ResourceChangedEvent;
import domain.AgentEvent;
import domain.AgentRuntimeState;
import domain.AgentState;
import domain.EventType;
import domain.TaskIds;
import domain.TaskStatus;
import domain.TransitionProposal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import decision.ExecutionGuard;
import policy.PolicyDecision;

public final class StateManager {
    private final EventStore store;
    private final ExecutionGuard executionGuard;
    private static final StateReducer REDUCER = new StateReducer();

    public StateManager(EventStore store) {
        this.store = store;
        this.executionGuard = new ExecutionGuard(store);
    }

    public EventStore eventStore() {
        return store;
    }

    public ExecutionGuard executionGuard() {
        return executionGuard;
    }

    public AgentRuntimeState load(String taskId) {
        return load(TaskIds.from(taskId));
    }

    public AgentRuntimeState load(UUID taskId) {
        return replay(taskId, store.getEvents(taskId));
    }

    /** Project the same stream read used for an optimistic append. */
    public static AgentRuntimeState replay(UUID taskId, List<AgentEvent> events) {
        AgentState state = AgentState.initial(taskId);
        String goal = null;
        var context = new ContextManager();
        AgentEvent last = null;
        for (AgentEvent event : events) {
            state = REDUCER.apply(state, event);
            if (event.type().negotiationEvent() || event.type() == EventType.ACTION_DECISION_BOUND) {
                continue;
            }
            context.apply(event);
            if (event.type() != EventType.CONTEXT_UPDATED && event.type() != EventType.ARTIFACT_STORED) {
                last = event;
            }
            var payload = event.payload();
            if (payload.path("goal").isTextual()) {
                goal = payload.get("goal").textValue();
            }
        }
        return new AgentRuntimeState(goal, state, context.values(), last, context.resources(), context.snapshots());
    }

    /** Derived events retain the UUID and timestamp of the source write, without advancing the stream. */
    public List<ResourceChangedEvent> resourceChanges(String taskId) {
        var changes = new java.util.ArrayList<ResourceChangedEvent>();
        var context = new ContextManager(changes::add);
        for (var event : store.getEvents(taskId)) {
            if (!event.type().negotiationEvent() && event.type() != EventType.ACTION_DECISION_BOUND) {
                context.apply(event);
            }
        }
        return List.copyOf(changes);
    }

    public List<Artifact> artifactHistory(String taskId) {
        return store.getEvents(taskId).stream().filter(event -> event.type() == EventType.ARTIFACT_STORED)
                .map(Artifact::fromEvent).toList();
    }

    public void updateResources(AgentRuntimeState state, Map<String, Object> updates) {
        if (state.lastEvent() == null || updates.isEmpty() || updates.keySet().stream().anyMatch(String::isBlank)
                || updates.containsKey("action") || updates.containsKey("targetStatus")) {
            throw new IllegalArgumentException("An existing task and named context resources are required");
        }
        append(state, EventType.CONTEXT_UPDATED, Map.of("outputs", Map.copyOf(updates)));
    }

    public void createTask(String taskId, String goal, Map<String, Object> inputs) {
        if (taskId == null || taskId.isBlank() || goal == null || goal.isBlank()) {
            throw new IllegalArgumentException("Task ID and goal are required");
        }
        append(new AgentRuntimeState(goal, AgentState.initial(taskId)), EventType.TASK_CREATED,
                Map.of("goal", goal, "outputs", Map.copyOf(inputs), "status", TaskStatus.CREATED.name()));
    }

    public void append(AgentRuntimeState state, EventType type, Map<String, Object> payload) {
        record(state.agentState(), AgentEvent.create(state.agentState(), type, payload));
    }

    public AgentState validate(AgentState state, AgentEvent event) {
        var keys = event.payload().path("outputs").fieldNames();
        while (keys.hasNext()) {
            var key = keys.next();
            if (key.startsWith("decision:")) {
                throw new IllegalArgumentException("Decision resources are reserved for negotiations");
            }
            if (key.startsWith("artifact:")) {
                throw new IllegalArgumentException("Use ArtifactManager to publish artifact resources");
            }
        }
        return REDUCER.apply(state, event);
    }

    public AgentState record(AgentState state, AgentEvent event) {
        AgentState next = validate(state, event);
        store.append(event, state.version());
        return next;
    }

    public void recordRejection(UUID taskId, TransitionProposal proposal, PolicyDecision decision) {
        recordProposal(taskId, proposal, EventType.PROPOSAL_REJECTED, decision.reason());
    }

    public void requestApproval(UUID taskId, TransitionProposal proposal) {
        recordProposal(taskId, proposal, EventType.APPROVAL_REQUESTED, null);
    }

    private void recordProposal(UUID taskId, TransitionProposal proposal, EventType eventType, String reason) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("agentName", proposal.agent().getName());
        payload.put("action", proposal.action());
        payload.put("targetStatus", proposal.targetStatus().name());
        if (reason != null) {
            payload.put("reason", reason);
        }
        append(load(taskId), eventType, payload);
    }
}
