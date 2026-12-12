package agents;

import domain.Action;
import domain.Agent;
import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class AgentRegistry {
    private final Map<String, Agent> agents;

    public AgentRegistry(Agent... agents) {
        this.agents = Arrays.stream(agents).collect(Collectors.toUnmodifiableMap(Agent::getName, Function.identity()));
        for (var action : Action.values()) {
            if (!this.agents.containsKey(action.role())) {
                throw new IllegalArgumentException("Missing role " + action.role());
            }
        }
    }

    public static AgentRegistry standard() {
        return new AgentRegistry(new ProductOwnerAgent(), new ArchitectAgent(), new DeveloperAgent(), new TesterAgent());
    }

    public boolean isRegistered(Agent agent) {
        return agent != null && agents.get(agent.getName()) == agent;
    }

    public Agent forAction(Action action) {
        return agents.get(action.role());
    }
}
