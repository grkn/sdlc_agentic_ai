package recovery;

import artifact.Artifact;
import decision.*;
import domain.*;
import execution.*;
import negotiation.*;
import sideeffect.SideEffect;
import state.EventStore;
import java.util.*;
import static execution.ExecutionCharacteristics.Reversibility;

/** The graph discovers candidates. Only recorded observations establish external effects. */
public final class ImpactGraph {
    public enum Usage { ALLOW, CONDITIONAL, BLOCK }
    public enum Outcome { KEEP, MODIFY, REGENERATE, INVALIDATE, ESCALATE }
    public record Link(UUID producer, UUID consumer, DependencyType type, Artifact artifact) {}
    public record Restriction(UUID review, UUID execution, UUID task, Usage usage, boolean released) {}
    public record Review(UUID change, Artifact artifact, UUID negotiation, Set<String> participants, Outcome outcome) {}
    public record Report(UUID scope, Set<UUID> decisions, Set<UUID> executions,
                         Set<UUID> tasks, Set<UUID> effects, Set<UUID> reviews) {}
    private final Journal j;
    private final EventStore store;
    public ImpactGraph(Journal journal, EventStore store) { this.j = journal; this.store = store; }

    public static Usage usage(DependencyType type, Reversibility r) {
        if (r == Reversibility.UNKNOWN || type == DependencyType.HARD) return Usage.BLOCK;
        return switch (type) {
            case DATA, SEMANTIC -> r == Reversibility.REVERSIBLE ? Usage.CONDITIONAL : Usage.BLOCK;
            case SOFT -> switch (r) {
                case REVERSIBLE -> Usage.ALLOW;
                case PARTIALLY_REVERSIBLE -> Usage.CONDITIONAL;
                default -> Usage.BLOCK;
            };
            case PROVENANCE -> r == Reversibility.REVERSIBLE ? Usage.ALLOW : Usage.CONDITIONAL;
            default -> Usage.BLOCK;
        };
    }

    private Map<UUID, AgentEvent> starts() {
        var starts = new LinkedHashMap<UUID, AgentEvent>();
        for (var task : j.ids(Hierarchy.Unit.class)) {
            if (j.require(task, Hierarchy.Unit.class).scope() == Hierarchy.Scope.TASK)
                for (var e : store.getEvents(task)) if (e.type().startsAction()) starts.put(e.eventId(), e);
        }
        return starts;
    }

    public void link(UUID producer, UUID consumer, DependencyType type, Artifact artifact) {
        var starts = starts();
        if (!starts.containsKey(producer) || !starts.containsKey(consumer) || producer.equals(consumer))
            throw new IllegalArgumentException("Expected two project executions");
        if (artifact != null && (!artifact.taskId().equals(starts.get(producer).taskId())
                || !new state.StateManager(store).artifactHistory(artifact.taskId().toString()).contains(artifact)))
            throw new IllegalArgumentException("Unverified artifact revision");
        var id = Journal.key(producer + "/" + consumer + "/" + (artifact == null ? "" : artifact.reference()));
        var link = new Link(producer, consumer, type, artifact);
        if (j.version(id) == 0) j.put(id, "EXECUTION_DEPENDENCY_REGISTERED", link);
        else if (!j.require(id, Link.class).equals(link)) throw new IllegalStateException("Immutable dependency");
    }

    public void authorizeConditional(UUID restriction, String reviewer, String evidence) {
        var current = j.require(restriction, Restriction.class);
        if (current.released() || current.usage() != Usage.CONDITIONAL
                || j.require(current.review(), Review.class).outcome() != null)
            throw new IllegalStateException("No conditional use awaiting approval");
        j.put(UUID.randomUUID(), "ARTIFACT_USE_APPROVED", new Hierarchy.Approval(reviewer, evidence, restriction, j.now()));
        release(restriction, current);
    }

    /** A blocked consumer needs a verified replacement before a rejected revision can be retired. */
    public void replace(UUID restriction, Artifact replacement, UUID negotiation, NegotiationEngine engine) {
        var current = j.require(restriction, Restriction.class);
        var review = j.require(current.review(), Review.class);
        var original = review.artifact();
        if (current.released() || review.outcome() == null || review.outcome() == Outcome.ESCALATE
                || !original.taskId().equals(replacement.taskId()) || !original.name().equals(replacement.name())
                || original.reference().version() >= replacement.reference().version())
            throw new IllegalStateException("Expected a newer revision of the reviewed artifact");
        var owner = original.taskId().toString();
        var vote = engine.session(owner, negotiation);
        var ref = replacement.reference();
        if (!vote.canReuseDecision() || !engine.graph(owner).require(vote.decisionId()).participants().containsAll(review.participants())
                || vote.decisionSnapshot().dependencies().stream().noneMatch(d -> d.resourceId().equals(Artifact.resourceId(original.name()))
                && d.version() == ref.version() && ref.contentHash().equals(d.contentHash()))
                || !vote.messages().stream().filter(m -> m.round() == vote.round()).findFirst().orElseThrow()
                .evidenceReferences().contains(restriction + "/REPLACE"))
            throw new IllegalStateException("Replacement needs a current, accepted vote");
        j.put(UUID.randomUUID(), "ARTIFACT_REPLACEMENT_VERIFIED", replacement);
        release(restriction, current);
    }

    private void release(UUID id, Restriction current) {
        j.put(id, "ARTIFACT_HOLD_RELEASED", new Restriction(current.review(), current.execution(), current.task(),
                current.usage(), true));
        new Hierarchy(j).hold(current.task(), id, false);
    }

    private void restrict(UUID review, UUID execution, UUID task, Usage usage) {
        var id = Journal.key(review + "/usage/" + execution);
        var prior = j.find(id, Restriction.class);
        if (prior.isPresent() && prior.get().usage() == usage) return;
        j.put(id, "ARTIFACT_USE_HELD", new Restriction(review, execution, task, usage, false));
        new Hierarchy(j).hold(task, id, true);
    }

    public void conclude(UUID reviewId, Outcome outcome, UUID votingTask, NegotiationEngine engine) {
        var review = j.require(reviewId, Review.class);
        var artifact = review.artifact();
        if (review.outcome() != null || !votingTask.equals(artifact.taskId())) throw new IllegalStateException("Review mismatch");
        var session = engine.session(votingTask.toString(), review.negotiation());
        var inputs = session.decisionSnapshot();
        if (!session.canReuseDecision() || inputs == null || inputs.dependencies().stream().noneMatch(d ->
                d.resourceId().equals(Artifact.resourceId(artifact.name())) && d.version() == artifact.reference().version()
                && d.contentHash().equals(artifact.reference().contentHash())))
            throw new IllegalStateException("Accepted vote for this revision required");
        var voters = engine.graph(votingTask.toString()).require(session.decisionId()).participants();
        var winning = session.messages().stream().filter(m -> m.round() == session.round()).findFirst().orElseThrow();
        if (!voters.containsAll(review.participants()) || !winning.evidenceReferences()
                .contains(reviewId + "/" + outcome)) throw new IllegalStateException("Missing participants or outcome evidence");
        j.put(reviewId, "ARTIFACT_REVIEWED", new Review(review.change(), artifact, review.negotiation(),
                review.participants(), Objects.requireNonNull(outcome)));
        for (var id : j.ids(Restriction.class)) {
            var current = j.require(id, Restriction.class);
            if (!current.review().equals(reviewId)) continue;
            if (outcome == Outcome.KEEP && !current.released()) release(id, current);
            if (outcome != Outcome.KEEP) restrict(reviewId, current.execution(), current.task(), Usage.BLOCK);
        }
    }

    public Report analyze(UUID task, String resource, UUID change) {
        var starts = starts();
        var decisions = store.impactAnalyzer(task.toString()).findAffectedDecisions(resource);
        var reservations = (ExecutionReservationStore) store;
        var queue = new ArrayDeque<UUID>();
        var taskEvents = store.getEvents(task);
        for (var e : starts.values()) {
            if (!e.taskId().equals(task)) continue;
            var binding = reservations.reservation(e.eventId()).map(r -> r.decisionVersions().keySet())
                    .orElseGet(() -> Set.copyOf(ExecutionGuard.bindings(taskEvents, Action.valueOf(e.payload().required("action").asText()))));
            if (!Collections.disjoint(binding, decisions)) queue.add(e.eventId());
        }
        for (var e : taskEvents) {
            if (e.type().endsAction() && context.ContextManager.readSnapshot(e).stream()
                    .flatMap(snapshot -> snapshot.dependencies().stream()).anyMatch(d -> d.resourceId().equals(resource)))
                queue.add(UUID.fromString(e.payload().required("executionId").asText()));
        }
        var seen = new LinkedHashSet<UUID>();
        var tasks = new HashSet<UUID>();
        tasks.add(task);
        var reviews = new HashSet<UUID>();
        var edges = new HashMap<UUID, List<Link>>();
        for (var edge : j.all(Link.class).toList()) edges.computeIfAbsent(edge.producer(), k -> new ArrayList<>()).add(edge);
        var effectChildren = new HashMap<UUID, Set<UUID>>();
        for (var child : j.all(SideEffect.class).toList()) {
            for (var parent : child.prerequisites()) {
                var source = j.require(parent, SideEffect.class).executionId();
                if (starts.containsKey(child.executionId()))
                    effectChildren.computeIfAbsent(source, k -> new HashSet<>()).add(child.executionId());
            }
        }
        while (!queue.isEmpty()) {
            var id = queue.remove();
            if (!seen.add(id)) continue;
            queue.addAll(effectChildren.getOrDefault(id, Set.of()));
            var start = starts.get(id);
            tasks.add(start.taskId());
            for (var edge : edges.getOrDefault(id, List.of())) {
                if (edge.artifact() != null) {
                    var artifact = edge.artifact();
                    var reviewId = Journal.key(change + "/" + artifact.reference());
                    var review = j.find(reviewId, Review.class).orElse(null);
                    if (review == null) {
                        var roles = new HashSet<String>();
                        roles.add(start.payload().required("agentName").asText());
                        for (var link : edges.get(id)) if (artifact.equals(link.artifact()))
                            roles.add(starts.get(link.consumer()).payload().required("agentName").asText());
                        review = new Review(change, artifact, UUID.randomUUID(), roles, null);
                        j.put(reviewId, "ARTIFACT_REVIEW_REQUESTED", review);
                    }
                    if (review.outcome() == Outcome.KEEP) {
                        var current = new state.StateManager(store).load(artifact.taskId()).resources()
                                .get(Artifact.resourceId(artifact.name()));
                        if (current != null && current.version() == artifact.reference().version()
                                && current.contentHash().equals(artifact.reference().contentHash())) continue;
                    }
                    reviews.add(reviewId);
                    var policy = review.outcome() == null ? usage(edge.type(), reservations.reservation(edge.consumer())
                            .map(r -> r.characteristics().reversibility()).orElse(Reversibility.UNKNOWN)) : Usage.BLOCK;
                    if (policy == Usage.ALLOW) continue;
                    restrict(reviewId, edge.consumer(), starts.get(edge.consumer()).taskId(), policy);
                }
                queue.add(edge.consumer());
            }
        }
        var effects = new HashSet<UUID>();
        for (var id : j.ids(SideEffect.class)) if (seen.contains(j.require(id, SideEffect.class).executionId())) effects.add(id);
        var workflows = new HashSet<UUID>();
        for (var t : tasks) workflows.add(j.require(t, Hierarchy.Unit.class).owner());
        var scope = workflows.size() > 1 ? j.project() : tasks.size() > 1 ? workflows.iterator().next() : task;
        return new Report(scope, decisions, Set.copyOf(seen), Set.copyOf(tasks), Set.copyOf(effects), Set.copyOf(reviews));
    }
}
