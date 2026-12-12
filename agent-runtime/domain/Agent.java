package domain;

public interface Agent {

    String getName();

    AgentResult execute(AgentContext context);
}
