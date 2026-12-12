package domain;

public interface Agent {

    String getName();

    default execution.ExecutionCharacteristics characteristics(Action action) {
        return new execution.ExecutionCharacteristics(
                execution.ExecutionCharacteristics.Reversibility.REVERSIBLE, true, false, false);
    }

    AgentResult execute(AgentContext context);
}
