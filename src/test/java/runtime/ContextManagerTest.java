package runtime;

import agents.AgentRegistry;
import agents.ArchitectAgent;
import agents.DeveloperAgent;
import agents.ProductOwnerAgent;
import agents.TesterAgent;
import context.ContextManager;
import domain.Action;
import domain.Agent;
import domain.AgentContext;
import domain.AgentResult;
import domain.AgentRuntimeState;
import domain.ContextAwareAgent;
import domain.ContextDependency;
import domain.ContextSnapshot;
import domain.EventType;
import execution.SdlcScheduler;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import state.ConcurrencyConflictException;
import state.InMemoryEventStore;
import state.StateManager;

import static org.junit.jupiter.api.Assertions.*;

class ContextManagerTest {
    private final InMemoryEventStore store = new InMemoryEventStore();
    private final StateManager states = new StateManager(store);
    private final SdlcWorkflow workflow = new SdlcWorkflow(store);
    private final ArchitectAgent architect = new ArchitectAgent();

    @Test
    void frontendUpdateAtVersion16KeepsDesignValidButAChangedAndRestoredInputDoesNot() {
        workflow.create("order", 90, 10, true);
        var completed = workflow.run("order");
        assertEquals(15, completed.agentState().version());
        var criterion = completed.sharedContext().get("acceptanceCriterion");
        var saved = completed.snapshots().get(Action.DESIGN);
        assertEquals(4, saved.stateVersion());

        states.updateResources(completed, Map.of("frontend", "v2"));
        var fresh = new SdlcWorkflow(store);
        var updated = fresh.run("order");
        assertEquals(16, updated.agentState().version());
        assertEquals(1, updated.agentState().retryCount());
        assertEquals(EventType.TEST_PASSED, updated.lastEvent().type());
        assertEquals(saved, updated.snapshots().get(Action.DESIGN));
        assertFalse(fresh.requiresCognitiveRetry("order", Action.DESIGN));

        states.updateResources(updated, Map.of("acceptanceCriterion", "New criterion"));
        assertTrue(fresh.requiresCognitiveRetry("order", Action.DESIGN));
        states.updateResources(fresh.load("order"), Map.of("acceptanceCriterion", criterion));
        var restored = fresh.load("order").resources().get("acceptanceCriterion");
        assertEquals(3, restored.version());
        assertEquals(completed.resources().get("acceptanceCriterion").contentHash(), restored.contentHash());
        assertTrue(fresh.requiresCognitiveRetry("order", Action.DESIGN));
    }

    @Test
    void equivalentObjectsDoNotAdvanceResourceVersion() {
        var pending = pendingDesign();
        states.updateResources(pending, Map.of("ui", Map.of("first", 1, "second", List.of(2))));
        var before = states.load("order");
        states.updateResources(before, Map.of("ui", Map.of("second", List.of(2), "first", 1)));
        var after = states.load("order");
        assertEquals(1, after.resources().get("ui").version());
        assertEquals(before.resources(), after.resources());
        assertEquals(64, after.resources().get("ui").contentHash().length());
        assertThrows(UnsupportedOperationException.class, () -> ((Map<?, ?>) after.sharedContext().get("ui")).clear());
    }

    @Test
    void capturesAdditionalReadsAndRefusesIncompleteCoverage() {
        var pending = pendingDesign();
        var inputs = new ContextManager.Inputs(pending, architect, Action.DESIGN);
        assertTrue(inputs.containsKey("omitSecondOnFirstAttempt"));
        var snapshot = inputs.snapshot().orElseThrow();
        assertTrue(snapshot.dependencies().contains(pending.resources().get("omitSecondOnFirstAttempt")));
        states.updateResources(pending, Map.of("omitSecondOnFirstAttempt", false));
        assertFalse(ContextManager.canReuse(snapshot, states.load("order"), architect, Action.DESIGN));

        assertNull(inputs.get("missing"));
        assertTrue(inputs.snapshot().isEmpty());
        var scan = new ContextManager.Inputs(pending, architect, Action.DESIGN);
        scan.forEach((key, value) -> {});
        assertTrue(scan.snapshot().isEmpty());
        Agent unmanaged = new Agent() {
            public String getName() { return architect.getName(); }
            public AgentResult execute(AgentContext context) { return architect.execute(context); }
        };
        assertTrue(new ContextManager.Inputs(pending, unmanaged, Action.DESIGN).snapshot().isEmpty());
        assertFalse(ContextManager.canReuse(snapshot, pending, unmanaged, Action.DESIGN));
        assertTrue(workflow.requiresCognitiveRetry("order", Action.DESIGN));
    }

    @Test
    void rejectsMissingDeclarationsForeignTasksAndWrongHashesEvenAtSameVersion() {
        var state = pendingDesign();
        var saved = new ContextManager.Inputs(state, architect, Action.DESIGN).snapshot().orElseThrow();
        var deps = new ArrayList<>(saved.dependencies());
        var first = deps.removeFirst();
        var partial = new ContextSnapshot(saved.contextId(), state.taskId(), 4, "Architect", deps, saved.createdAt());
        assertFalse(ContextManager.canReuse(partial, state, architect, Action.DESIGN));
        deps.add(new ContextDependency(first.resourceId(), first.version(), "different"));
        var corrupt = new ContextSnapshot(saved.contextId(), state.taskId(), 4, "Architect", deps, saved.createdAt());
        assertFalse(ContextManager.canReuse(corrupt, state, architect, Action.DESIGN));
        var foreign = new ContextSnapshot(saved.contextId(), UUID.randomUUID(), 4, "Architect",
                saved.dependencies(), saved.createdAt());
        assertFalse(ContextManager.canReuse(foreign, state, architect, Action.DESIGN));
    }

    @Test
    void unrelatedConcurrentWriteRetriesOnlyTheAppend() {
        var pending = pendingDesign();
        var calls = new ArrayList<Long>();
        states.updateResources(pending, Map.of("frontend", "updated"));
        scheduler(calls).executePending(pending);
        var state = states.load("order");
        assertEquals(List.of(4L), calls);
        assertEquals(6, state.agentState().version());
        assertEquals(4, state.snapshots().get(Action.DESIGN).stateVersion());
        assertEquals("updated", state.sharedContext().get("frontend"));
        assertEquals(EventType.DESIGN_COMPLETED, state.lastEvent().type());
        assertEquals(pending.lastEvent().eventId().toString(), state.lastEvent().payload().get("executionId").asText());
    }

    @Test
    void concurrentInputChangeRecomputesAgainstNewValues() {
        var pending = pendingDesign();
        var calls = new ArrayList<Long>();
        states.updateResources(pending, Map.of("first", 95, "expected", 105));
        scheduler(calls).executePending(pending);
        var state = states.load("order");
        assertEquals(List.of(4L, 5L), calls);
        assertEquals(105, state.sharedContext().get("reference"));
        assertEquals(5, state.snapshots().get(Action.DESIGN).stateVersion());
        assertEquals(0, state.agentState().retryCount());
    }

    @Test
    void conflictingOutputAndSupersededWorkAreNeverOverwritten() {
        var pending = pendingDesign();
        var scheduler = scheduler(new ArrayList<>());
        states.updateResources(pending, Map.of("design", "concurrent"));
        assertThrows(ConcurrencyConflictException.class, () -> scheduler.executePending(pending));
        var current = states.load("order");
        assertEquals("concurrent", current.sharedContext().get("design"));
        scheduler.executePending(current);
        assertThrows(ConcurrencyConflictException.class, () -> scheduler.executePending(current));
        assertEquals(6, states.load("order").agentState().version());
    }

    private AgentRuntimeState pendingDesign() {
        workflow.create("order", 90, 10, true);
        workflow.step("order");
        workflow.step("order");
        return workflow.step("order");
    }

    private SdlcScheduler scheduler(List<Long> calls) {
        ContextAwareAgent countingArchitect = new ContextAwareAgent() {
            public String getName() { return architect.getName(); }
            public Set<String> dependencies(Action action) { return architect.dependencies(action); }
            public AgentResult execute(AgentContext context) {
                calls.add(context.stateVersion());
                return architect.execute(context);
            }
        };
        return new SdlcScheduler(states, new AgentRegistry(new ProductOwnerAgent(), countingArchitect,
                new DeveloperAgent(), new TesterAgent()));
    }
}
