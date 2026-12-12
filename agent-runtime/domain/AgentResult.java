package domain;

import java.util.Map;

public record AgentResult(TaskStatus status, String detail, Map<String, Object> outputs) {
    public AgentResult {
        outputs = Map.copyOf(outputs);
    }

    public AgentResult(TaskStatus status, String detail) {
        this(status, detail, Map.of());
    }
}
