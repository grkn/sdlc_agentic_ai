package domain;

public enum Action {
    DEFINE_REQUIREMENT("Product Owner"),
    DESIGN("Architect"),
    IMPLEMENT("Developer"),
    REWORK("Developer"),
    TEST("Tester");

    private final String role;

    Action(String role) {
        this.role = role;
    }

    public String role() {
        return role;
    }

    public EventType started() {
        return switch (this) {
            case DEFINE_REQUIREMENT -> EventType.PRODUCT_OWNER_STARTED;
            case DESIGN -> EventType.ARCHITECT_STARTED;
            case IMPLEMENT, REWORK -> EventType.DEVELOPER_STARTED;
            case TEST -> EventType.TEST_STARTED;
        };
    }

    public EventType result(TaskStatus status) {
        if (status == TaskStatus.FAILED) {
            return this == TEST ? EventType.TEST_FAILED : EventType.AGENT_FAILED;
        }
        if (status != target()) {
            throw new IllegalArgumentException("Unexpected result for " + this + ": " + status);
        }
        return switch (this) {
            case DEFINE_REQUIREMENT -> EventType.REQUIREMENT_DEFINED;
            case DESIGN -> EventType.DESIGN_COMPLETED;
            case IMPLEMENT, REWORK -> EventType.CODE_GENERATED;
            case TEST -> EventType.TEST_PASSED;
        };
    }

    public TaskStatus target() {
        return switch (this) {
            case DEFINE_REQUIREMENT -> TaskStatus.REQUIREMENTS_READY;
            case DESIGN -> TaskStatus.DESIGN_READY;
            case IMPLEMENT, REWORK -> TaskStatus.CODE_READY;
            case TEST -> TaskStatus.COMPLETED;
        };
    }
}
