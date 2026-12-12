package state;

import domain.Action;
import domain.AgentEvent;
import domain.AgentState;
import domain.TaskStatus;

public class StateReducer {
    public AgentState apply(AgentState state, AgentEvent event) {
        if (event.sequence() != state.version() + 1) {
            throw new IllegalStateException("Invalid event sequence");
        }
        if (!state.taskId().equals(event.taskId())) {
            throw new IllegalArgumentException("Expected event for task " + state.taskId());
        }
        if (event.schemaVersion() != AgentEvent.CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported schema version " + event.schemaVersion()
                    + " for event " + event.eventId());
        }

        var taskId = state.taskId();
        long version = event.sequence();
        int retries = state.retryCount();
        return switch (event.type()) {
            case TASK_CREATED -> new AgentState(taskId, version, TaskStatus.CREATED, null, retries);
            case PRODUCT_OWNER_STARTED -> new AgentState(taskId, version, TaskStatus.DEFINING_REQUIREMENTS,
                    Action.DEFINE_REQUIREMENT.role(), retries);
            case REQUIREMENT_DEFINED -> new AgentState(taskId, version, TaskStatus.REQUIREMENTS_READY, null, retries);
            case ARCHITECT_STARTED -> new AgentState(taskId, version, TaskStatus.DESIGNING, Action.DESIGN.role(), retries);
            case DESIGN_COMPLETED -> new AgentState(taskId, version, TaskStatus.DESIGN_READY, null, retries);
            case DEVELOPER_STARTED -> {
                // Legacy streams started rework directly, without a RETRY_REQUESTED event.
                boolean legacyRetry = !event.payload().has("recoveryOf") && state.status() != TaskStatus.RETRY_PENDING
                        && Action.REWORK.name().equals(event.payload().path("action").asText());
                yield new AgentState(taskId, version, TaskStatus.RUNNING, Action.IMPLEMENT.role(),
                        legacyRetry ? retries + 1 : retries);
            }
            case CODE_GENERATED -> new AgentState(taskId, version, TaskStatus.CODE_READY, null, retries);
            case TEST_STARTED -> new AgentState(taskId, version, TaskStatus.TESTING, Action.TEST.role(), retries);
            case TEST_FAILED -> new AgentState(taskId, version, TaskStatus.FAILED, Action.TEST.role(), retries);
            case RETRY_REQUESTED -> new AgentState(taskId, version, TaskStatus.RETRY_PENDING,
                    Action.REWORK.role(), retries + 1);
            case TEST_PASSED -> new AgentState(taskId, version, TaskStatus.COMPLETED, Action.TEST.role(), retries);
            case AGENT_FAILED -> new AgentState(taskId, version, TaskStatus.FAILED, null, retries);
            case ACTION_DECISION_BOUND, CONTEXT_UPDATED, ARTIFACT_STORED, NEGOTIATION_MESSAGE, NEGOTIATION_CLOSED, FAILURE_CLASSIFIED,
                    APPROVAL_REQUESTED, PROPOSAL_REJECTED ->
                    new AgentState(taskId, version, state.status(), state.currentAgent(), retries);
            default -> throw new UnsupportedOperationException(event.type().name());
        };
    }
}
