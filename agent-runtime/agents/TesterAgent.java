package agents;

import domain.Action;
import domain.ContextAwareAgent;
import domain.AgentContext;
import domain.AgentResult;
import domain.TaskStatus;
import java.util.Map;
import java.util.Set;

public final class TesterAgent implements ContextAwareAgent {
    @Override
    public Set<String> dependencies(Action action) {
        return Set.of("first", "second", "expected", "implementation");
    }

    @Override
    public String getName() {
        return "Tester";
    }

    @Override
    public AgentResult execute(AgentContext context) {
        var input = context.sharedContext();
        int expected = (int) input.get("expected");
        var implementation = Calculation.valueOf((String) input.get("implementation"));
        int actual = implementation.total((int) input.get("first"), (int) input.get("second"));
        boolean passed = expected == actual;
        String assertion = (passed ? "PASS" : "FAIL") + " expected " + expected + ", actual " + actual;
        return new AgentResult(passed ? TaskStatus.COMPLETED : TaskStatus.FAILED, assertion,
                Map.of("actual", actual, "assertionPassed", passed));
    }
}
