package execution;

import context.ContextManager;
import domain.Action;
import domain.AgentContext;
import domain.AgentEvent;
import domain.AgentResult;
import domain.AgentRuntimeState;
import domain.AgentState;
import domain.TaskStatus;
import domain.TransitionProposal;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@FunctionalInterface
public interface AgentExecutor {
    AgentEvent execute(AgentState state, TransitionProposal proposal);

    static AgentExecutor direct() {
        return (state, proposal) -> direct(Map.of(), UUID.randomUUID().toString()).execute(state, proposal);
    }

    static AgentExecutor direct(Map<String, Object> sharedContext, String executionId) {
        return (state, proposal) -> direct(new AgentRuntimeState(null, state, sharedContext, null), executionId)
                .execute(state, proposal);
    }

    static AgentExecutor direct(AgentRuntimeState runtime, String executionId) {
        return (state, proposal) -> {
            if (!runtime.agentState().equals(state)) {
                throw new IllegalArgumentException("Execution state does not match the context");
            }
            var action = Action.valueOf(proposal.action());
            var inputs = new ContextManager.Inputs(runtime, proposal.agent(), action);
            AgentContext context = new AgentContext(
                    state.taskId().toString(), executionId, state.version(),
                    Collections.unmodifiableMap(inputs));
            AgentResult result;
            try {
                result = proposal.agent().execute(context);
            } catch (UncheckedIOException failure) {
                result = new AgentResult(TaskStatus.FAILED, failure.getMessage(),
                        Map.of("failureKind", "INFRASTRUCTURE_ERROR"));
            }
            var type = action.result(result.status());
            var payload = new HashMap<String, Object>(Map.of(
                    "executionId", context.executionId(),
                    "agentName", proposal.agent().getName(),
                    "action", proposal.action(),
                    "outputs", result.outputs(),
                    "status", result.status().name(),
                    "detail", result.detail() == null ? "" : result.detail()));
            if (!"INFRASTRUCTURE_ERROR".equals(result.outputs().get("failureKind"))) {
                inputs.snapshot().ifPresent(snapshot -> payload.put("contextSnapshot", snapshot));
            }
            return AgentEvent.create(state, type, payload);
        };
    }
}
