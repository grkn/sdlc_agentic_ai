package reasoning.integration;

import context.ContextManager;
import decision.RevalidationEngine;
import domain.*;
import reasoning.domain.ReasoningSession.*;
import recovery.*;
import state.StateManager;
import java.util.*;
import java.time.Instant;

/** Uses the same task stream and decision graph as execution. */
public record ContextManagerPort(StateManager states, UUID project) {
    public Context capture(UUID task, Requirements requirements, Set<String> inputs, Instant now) {
        var current = states.load(task);
        if (inputs.isEmpty() || !((RecoveryStore)states.eventStore()).projectOf(task).filter(project::equals).isPresent())
            throw new IllegalArgumentException("Attach the task and declare its inputs");
        var dependencies = inputs.stream().sorted().map(k -> Objects.requireNonNull(current.resources().get(k),k)).toList();
        var snapshot = new ContextSnapshot(UUID.randomUUID(), task, current.agentState().version(),
                "Reasoning", dependencies, now);
        var values = new TreeMap<String,String>();
        for (var key : inputs) values.put(key, Journal.JSON.valueToTree(current.sharedContext().get(key)).toString());
        var fingerprint = ContextManager.hash(List.of(task,current.lastEvent().eventId(),current.goal(),dependencies,requirements.functional(),
                requirements.nonFunctional(),new TreeSet<>(requirements.hard()),requirements.soft(),
                new TreeSet<>(requirements.decisions()),requirements.constraintVersion()));
        var result = new Context(current.goal(),current.lastEvent().eventId(),snapshot,requirements,values,fingerprint);
        if (!valid(result)) throw new IllegalStateException("Stale task inputs");
        return result;
    }

    public boolean valid(Context context) {
        var task = context.snapshot().taskId();
        var events = states.eventStore().getEvents(task);
        var current = StateManager.replay(task,events);
        if (!context.taskEvent().equals(current.lastEvent().eventId()) ||
                !context.goal().equals(current.goal()) || !ContextManager.changedResources(context.snapshot(), current).isEmpty())
            return false;
        if (context.requirements().decisions().isEmpty()) return true;
        var review = RevalidationEngine.replay(task,events);
        return context.requirements().decisions().stream()
                .allMatch(id -> review.result().validity().get(id) == decision.DecisionStatus.VALID);
    }
}
