package recovery;

import decision.DecisionStatus;
import negotiation.NegotiationEngine;
import java.util.*;

/** A scoped exception names a specific accepted parent and child. It never edits the parent. */
public final class ScopedDecisions {
    public record Binding(UUID scope, UUID votingTask, UUID decision, UUID parent, UUID negotiation, boolean approved) {}
    private final Journal j;
    private final NegotiationEngine engine;
    public ScopedDecisions(Journal j, NegotiationEngine engine) { this.j = j; this.engine = engine; }

    private boolean contains(UUID scope, UUID node) {
        for (var id = node; id != null; id = j.require(id, Hierarchy.Unit.class).owner())
            if (scope.equals(id)) return true;
        return false;
    }

    public UUID declare(UUID scope, UUID task, UUID decision, UUID conflictingParent) {
        j.require(scope, Hierarchy.Unit.class);
        if (!contains(scope, task) || engine.decisionValidity(task.toString(), decision) != DecisionStatus.VALID)
            throw new IllegalStateException("Decision outside scope or not valid");
        UUID id = Journal.key("scope/" + scope + "/" + decision);
        if (j.version(id) > 0) throw new IllegalStateException("Already declared");
        if (conflictingParent != null) {
            var parent = j.require(conflictingParent, Binding.class);
            if (parent.scope().equals(scope) || !usable(conflictingParent, scope))
                throw new IllegalArgumentException("Expected applicable higher-level decision");
        }
        j.put(id, conflictingParent == null ? "DECISION_SCOPED" : "EXCEPTION_NEGOTIATION_REQUESTED",
                new Binding(scope, task, decision, conflictingParent, conflictingParent == null ? null : UUID.randomUUID(),
                        conflictingParent == null));
        return id;
    }

    public void acceptException(UUID id) {
        var binding = j.require(id, Binding.class);
        if (binding.approved() || !usable(binding.parent(), binding.scope())) throw new IllegalStateException("Invalid parent");
        var parent = j.require(binding.parent(), Binding.class);
        var vote = engine.session(parent.votingTask().toString(), binding.negotiation());
        if (!vote.canReuseDecision() || !vote.messages().stream().filter(m -> m.round() == vote.round()).findFirst().orElseThrow().evidenceReferences().contains(id.toString()))
            throw new IllegalStateException("Expected approval referencing the exception");
        j.put(id, "EXCEPTION_ACCEPTED", new Binding(binding.scope(), binding.votingTask(), binding.decision(),
                binding.parent(), binding.negotiation(), true));
    }

    public boolean usable(UUID id, UUID consumer) {
        var binding = j.require(id, Binding.class);
        if (!binding.approved() || !contains(binding.scope(), consumer)
                || engine.decisionValidity(binding.votingTask().toString(), binding.decision()) != DecisionStatus.VALID)
            return false;
        if (binding.parent() == null) return true;
        var parent = j.require(binding.parent(), Binding.class);
        return usable(binding.parent(), binding.scope())
                && engine.session(parent.votingTask().toString(), binding.negotiation()).canReuseDecision();
    }
}
