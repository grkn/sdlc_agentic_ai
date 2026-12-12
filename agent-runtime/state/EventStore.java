package state;

import decision.ChangeImpactAnalyzer;
import decision.DecisionDependencyGraph;
import domain.AgentEvent;
import domain.TaskIds;
import java.util.List;
import java.util.UUID;

public interface EventStore {
    default ChangeImpactAnalyzer impactAnalyzer(String taskId) {
        return resourceId -> DecisionDependencyGraph.replay(getEvents(taskId)).findAffectedDecisions(resourceId);
    }

    default void append(AgentEvent event) {
        append(event, event.sequence() - 1);
    }

    /** Commit the next event only if the task is still at the version read by the caller. */
    void append(AgentEvent event, long expectedVersion);

    static void validateSequence(AgentEvent event, long expectedVersion) {
        if (expectedVersion < 0 || event.sequence() <= 0 || event.sequence() - 1 != expectedVersion) {
            throw new IllegalArgumentException("Sequence must be the next positive version after " + expectedVersion);
        }
    }

    /** Returns the task's events in ascending sequence order. */
    List<AgentEvent> getEvents(UUID taskId);

    default List<AgentEvent> getEvents(String taskId) {
        return getEvents(TaskIds.from(taskId));
    }
}
