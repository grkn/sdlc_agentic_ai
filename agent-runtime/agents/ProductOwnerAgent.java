package agents;

import domain.Action;
import domain.ContextAwareAgent;
import domain.AgentContext;
import domain.AgentResult;
import domain.TaskStatus;
import java.util.Map;
import java.util.Set;

public final class ProductOwnerAgent implements ContextAwareAgent {
    @Override
    public Set<String> dependencies(Action action) {
        return Set.of("first", "second");
    }

    @Override
    public String getName() {
        return "Product Owner";
    }

    @Override
    public AgentResult execute(AgentContext context) {
        var input = context.sharedContext();
        int first = (int) input.get("first");
        int second = (int) input.get("second");
        // The acceptance oracle is independent of the implementation selected by Developer.
        int expected = Math.toIntExact((long) first + second);
        String criterion = "Both line items must be included: " + first + " + " + second + " = " + expected;
        return new AgentResult(TaskStatus.REQUIREMENTS_READY, criterion,
                Map.of("acceptanceCriterion", criterion, "expected", expected));
    }
}
