package domain;

public enum EventType {
    TASK_CREATED,
    CONTEXT_UPDATED,
    ARTIFACT_STORED,
    ACTION_DECISION_BOUND,
    NEGOTIATION_MESSAGE,
    NEGOTIATION_CLOSED,
    DEVELOPER_STARTED,
    CODE_GENERATED,
    TEST_STARTED,
    TEST_FAILED,
    RETRY_REQUESTED,
    TEST_PASSED,
    PRODUCT_OWNER_STARTED,
    REQUIREMENT_DEFINED,
    ARCHITECT_STARTED,
    DESIGN_COMPLETED,
    AGENT_FAILED,
    FAILURE_CLASSIFIED,
    PROPOSAL_REJECTED,
    APPROVAL_REQUESTED;

    public boolean negotiationEvent() {
        return this == NEGOTIATION_MESSAGE || this == NEGOTIATION_CLOSED;
    }

    public boolean startsAction() {
        return switch (this) {
            case PRODUCT_OWNER_STARTED, ARCHITECT_STARTED, DEVELOPER_STARTED, TEST_STARTED -> true;
            default -> false;
        };
    }

    public boolean endsAction() {
        return switch (this) {
            case REQUIREMENT_DEFINED, DESIGN_COMPLETED, CODE_GENERATED, TEST_PASSED, TEST_FAILED, AGENT_FAILED -> true;
            default -> false;
        };
    }
}
