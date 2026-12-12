package decision;

import domain.Action;
import domain.AgentEvent;
import domain.AgentRuntimeState;
import domain.EventType;
import domain.TaskIds;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import state.ConcurrencyConflictException;
import state.EventStore;
import state.StateManager;

/** An action may depend on multiple decision roots and all their transitive prerequisites. */
public final class ExecutionGuard {
    private final EventStore store;

    public ExecutionGuard(EventStore store) {
        this.store = store;
    }

    public void bind(String taskId, Action action, UUID decisionId) {
        bindAll(taskId, action, List.of(decisionId));
    }

    public void bindAll(String taskId, Action action, List<UUID> decisions) {
        var ids = List.copyOf(decisions);
        if (ids.isEmpty() || ids.stream().distinct().count() != ids.size()) {
            throw new IllegalArgumentException("Distinct decision roots required");
        }
        var task = TaskIds.from(taskId);
        var events = store.getEvents(task);
        var review = RevalidationEngine.replay(task, events);
        ids.forEach(review::requireValid);
        var previous = bindings(events, action);
        if (previous.equals(ids)) return;
        var covered = new java.util.HashSet<UUID>();
        for (var id : ids) {
            for (var ancestor = id; ancestor != null && covered.add(ancestor);
                 ancestor = review.graph().require(ancestor).replaces()) { }
        }
        if (!covered.containsAll(previous)) throw new IllegalArgumentException("Cannot drop previous decision roots");
        var state = StateManager.replay(task, events).agentState();
        store.append(AgentEvent.create(state, EventType.ACTION_DECISION_BOUND,
                Map.of("action", action.name(), "decisionId", ids.getFirst(), "decisionIds", ids)), state.version());
    }

    public void check(AgentRuntimeState state, Action action) {
        var events = store.getEvents(state.taskId());
        if (events.stream().noneMatch(event -> event.type() == EventType.ACTION_DECISION_BOUND)) {
            return;
        }
        var ids = bindings(events, action);
        if (!ids.isEmpty()) {
            ids.forEach(RevalidationEngine.replay(state.taskId(), events)::requireValid);
            if (events.getLast().sequence() != state.agentState().version()) {
                throw new ConcurrencyConflictException(state.taskId(), state.agentState().version());
            }
        }
    }

    public static UUID binding(List<AgentEvent> events, Action action) {
        return bindings(events, action).stream().findFirst().orElse(null);
    }

    public static List<UUID> bindings(List<AgentEvent> events, Action action) {
        for (var event : events.reversed()) {
            if (event.type() == EventType.ACTION_DECISION_BOUND
                    && action.name().equals(event.payload().required("action").asText())) {
                var ids = new java.util.ArrayList<UUID>();
                event.payload().path("decisionIds").forEach(node -> ids.add(UUID.fromString(node.asText())));
                if (ids.isEmpty()) ids.add(UUID.fromString(event.payload().required("decisionId").asText()));
                return List.copyOf(ids);
            }
        }
        return List.of();
    }
}
