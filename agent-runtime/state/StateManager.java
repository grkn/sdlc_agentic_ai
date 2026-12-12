package state;

import context.ContextManager;
import domain.AgentEvent;
import domain.AgentRuntimeState;
import domain.AgentState;
import domain.EventType;
import domain.TaskIds;
import domain.TaskStatus;
import domain.TransitionProposal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import policy.PolicyDecision;

public final class StateManager {
    private final EventStore store;
    private final StateReducer reducer = new StateReducer();

    public StateManager(EventStore store) {
        this.store = store;
    }

    public AgentRuntimeState load(String taskId) {
        return load(TaskIds.from(taskId));
    }

    public AgentRuntimeState load(UUID taskId) {
        AgentState state = AgentState.initial(taskId);
        String goal = null;
        var context = new ContextManager();
        AgentEvent last = null;
        for (AgentEvent event : store.getEvents(taskId)) {
            state = reducer.apply(state, event);
            if (event.type().negotiationEvent()) {
                continue;
            }
            context.apply(event);
            if (event.type() != EventType.CONTEXT_UPDATED) {
                last = event;
            }
            var payload = event.payload();
            if (payload.path("goal").isTextual()) {
                goal = payload.get("goal").textValue();
            }
        }
        return new AgentRuntimeState(goal, state, context.values(), last, context.resources(), context.snapshots());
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

    public AgentState record(AgentState state, AgentEvent event) {
        AgentState next = reducer.apply(state, event);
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
