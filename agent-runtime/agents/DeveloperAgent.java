package agents;

import domain.Action;
import domain.ContextAwareAgent;
import domain.AgentContext;
import domain.AgentResult;
import domain.TaskStatus;
import java.util.Map;
import java.util.Set;

public final class DeveloperAgent implements ContextAwareAgent {
    @Override
    public Set<String> dependencies(Action action) {
        return action == Action.IMPLEMENT
                ? Set.of("first", "second", "design", "omitSecondOnFirstAttempt")
                : Set.of("first", "second", "design");
    }

    @Override
    public String getName() {
        return "Developer";
    }

    @Override
    public AgentResult execute(AgentContext context) {
        var input = context.sharedContext();
        boolean firstAttempt = Action.IMPLEMENT.name().equals(input.get("action"));
        var implementation = firstAttempt && Boolean.TRUE.equals(input.get("omitSecondOnFirstAttempt"))
                ? Calculation.FIRST_ONLY : Calculation.valueOf((String) input.get("design"));
        int total = implementation.total((int) input.get("first"), (int) input.get("second"));
        return new AgentResult(TaskStatus.CODE_READY, implementation + " returned " + total,
                Map.of("implementation", implementation.name(), "developerResult", total));
    }
}
