package execution;

import agents.AgentRegistry;
import context.ContextManager;
import domain.Action;
import domain.Agent;
import domain.AgentEvent;
import domain.AgentRuntimeState;
import domain.ContextAwareAgent;
import domain.EventType;
import domain.TransitionProposal;
import java.util.Map;
import java.util.Objects;
import state.ConcurrencyConflictException;
import state.StateManager;

/** One outstanding action per task. The scheduling event is also the durable work item. */
public final class SdlcScheduler implements AgentScheduler {
    private static final int MAX_CONFLICT_RETRIES = 2;
    private final StateManager states;
    private final AgentRegistry agents;

    public SdlcScheduler(StateManager states, AgentRegistry agents) {
        this.states = states;
        this.agents = agents;
    }

    @Override
    public void schedule(TransitionProposal proposal) {
        var state = states.load(proposal.taskId());
        if (state.agentState().version() != proposal.stateVersion()) {
            throw new IllegalStateException("Stale proposal for " + proposal.taskId());
        }
        var action = Action.valueOf(proposal.action());
        var type = action == Action.REWORK ? EventType.RETRY_REQUESTED : action.started();
        states.append(state, type, Map.of(
                "action", proposal.action(), "agentName", proposal.agent().getName(),
                "targetStatus", proposal.targetStatus().name()));
    }

    public void startRetry(AgentRuntimeState state) {
        var event = state.lastEvent();
        if (event.type() != EventType.RETRY_REQUESTED) {
            throw new IllegalStateException("No pending retry");
        }
        var action = Action.REWORK;
        states.append(state, action.started(), Map.of(
                "agentName", action.role(), "action", action.name(), "targetStatus", action.target().name()));
    }

    public void executePending(AgentRuntimeState state) {
        var event = state.lastEvent();
        if (!event.type().startsAction()) {
            throw new IllegalStateException("No scheduled action");
        }
        var payload = event.payload();
        var action = Action.valueOf(payload.required("action").asText());
        var agent = agents.forAction(action);
        String target = payload.path("targetStatus").asText();
        // Existing non-test work items used RUNNING for every successful handoff.
        boolean legacyTarget = action != Action.TEST && "RUNNING".equals(target);
        if (event.type() != action.started() || !agent.getName().equals(payload.path("agentName").asText())
                || (!legacyTarget && !action.target().name().equals(target))) {
            throw new IllegalStateException("Invalid scheduled role or target");
        }
        var result = execute(state, agent, action);
        for (int attempt = 0; ; attempt++) {
            try {
                states.record(state.agentState(), result);
                return;
            } catch (ConcurrencyConflictException conflict) {
                if (attempt >= MAX_CONFLICT_RETRIES || !(agent instanceof ContextAwareAgent)) {
                    throw conflict;
                }
                var latest = states.load(state.taskId());
                if (latest.lastEvent() == null || !event.eventId().equals(latest.lastEvent().eventId())
                        || outputsChanged(result, state, latest)) {
                    throw conflict;
                }
                var snapshot = ContextManager.readSnapshot(result).orElse(null);
                if (ContextManager.canReuse(snapshot, latest, agent, action)) {
                    // Keep the original execution and input snapshot. Only the append sequence changes.
                    result = new AgentEvent(result.eventId(), result.taskId(), latest.agentState().version() + 1,
                            result.type(), result.schemaVersion(), result.occurredAt(), result.payload());
                } else {
                    result = execute(latest, agent, action);
                }
                state = latest;
            }
        }
    }

    private AgentEvent execute(AgentRuntimeState state, Agent agent, Action action) {
        var proposal = new TransitionProposal(agent, action.name(), action.target()).forState(state);
        var executor = AgentExecutor.direct(state, state.lastEvent().eventId().toString());
        return executor.execute(state.agentState(), proposal);
    }

    private boolean outputsChanged(AgentEvent result, AgentRuntimeState before, AgentRuntimeState after) {
        var keys = result.payload().path("outputs").fieldNames();
        while (keys.hasNext()) {
            var key = keys.next();
            if (!Objects.equals(before.resources().get(key), after.resources().get(key))) {
                return true;
            }
        }
        return false;
    }
}
