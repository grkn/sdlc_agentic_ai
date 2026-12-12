package agents;

import domain.Action;
import domain.ContextAwareAgent;
import domain.AgentContext;
import domain.AgentResult;
import domain.TaskStatus;
import java.util.Map;
import java.util.Set;

public final class ArchitectAgent implements ContextAwareAgent {
    @Override
    public Set<String> dependencies(Action action) {
        return Set.of("first", "second", "expected", "acceptanceCriterion");
    }

    @Override
    public String getName() {
        return "Architect";
    }

    @Override
    public AgentResult execute(AgentContext context) {
        var input = context.sharedContext();
        var design = Calculation.ADD_EXACT;
        int reference = design.total((int) input.get("first"), (int) input.get("second"));
        if (!Integer.valueOf(reference).equals(input.get("expected"))) {
            throw new IllegalStateException("Design cannot satisfy the acceptance criterion");
        }
        return new AgentResult(TaskStatus.DESIGN_READY, "Use checked integer addition for both line items",
                Map.of("design", design.name(), "reference", reference));
    }
}
