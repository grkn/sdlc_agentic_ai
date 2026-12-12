package negotiation;

import agents.AgentRegistry;
import decision.ChangeImpactAnalyzer;
import decision.DecisionDependencyGraph;
import decision.DecisionStatus;
import decision.DecisionProvenance.Generation;
import decision.DependencyType;
import negotiation.NegotiationLog.Declaration;
import java.util.Map;
import domain.Agent;
import domain.AgentRuntimeState;
import domain.ContextSnapshot;
import domain.TaskIds;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.ToLongFunction;
import negotiation.ConflictResolver.Cause;
import negotiation.NegotiationSession.Status;
import state.ConcurrencyConflictException;
import state.EventStore;

public final class NegotiationEngine {
    private static final int MAX_CONFLICT_RETRIES = 4;
    private final EventStore store;
    private final AgentRegistry agents;
    private final NegotiationBudget budget;
    private final ConsensusStrategy consensus;
    private final DecisionAuthority authority;
    private final ConflictResolver resolver;
    private final ToLongFunction<NegotiationMessage> tokenCounter;
    private final Clock clock;

    public NegotiationEngine(EventStore store, AgentRegistry agents) {
        this(store, agents, NegotiationBudget.DEFAULT);
    }

    public NegotiationEngine(EventStore store, AgentRegistry agents, NegotiationBudget budget) {
        this(store, agents, budget, ConsensusStrategy.approvals(1), (sender, message) -> true,
                (session, cause) -> Status.ESCALATED, NegotiationEngine::estimateTokens, Clock.systemUTC());
    }

    public NegotiationEngine(EventStore store, AgentRegistry agents, NegotiationBudget budget,
                             ConsensusStrategy consensus, DecisionAuthority authority, ConflictResolver resolver,
                             ToLongFunction<NegotiationMessage> tokenCounter, Clock clock) {
        this.store = Objects.requireNonNull(store);
        this.agents = Objects.requireNonNull(agents);
        this.budget = Objects.requireNonNull(budget);
        this.consensus = Objects.requireNonNull(consensus);
        this.authority = Objects.requireNonNull(authority);
        this.resolver = Objects.requireNonNull(resolver);
        this.tokenCounter = Objects.requireNonNull(tokenCounter);
        this.clock = Objects.requireNonNull(clock);
    }

    public NegotiationSession submit(String taskId, Agent sender, NegotiationMessage message) {
        authorize(sender, message);
        return process(TaskIds.from(taskId), message.negotiationId(), message, Declaration.NONE);
    }

    /** Pin the inputs the author actually used, including across optimistic append retries. */
    public NegotiationSession submit(AgentRuntimeState state, Agent sender, NegotiationMessage message,
                                     Set<String> resourceIds) {
        return propose(state, sender, message, resourceIds, Map.of(), null, null);
    }

    public NegotiationSession submit(AgentRuntimeState state, Agent sender, NegotiationMessage message,
                                     Map<String, DependencyType> dependencyTypes) {
        return submit(state, sender, message, dependencyTypes, null);
    }

    public NegotiationSession submit(AgentRuntimeState state, Agent sender, NegotiationMessage message,
                                     Map<String, DependencyType> dependencyTypes, Generation generation) {
        var types = Map.copyOf(dependencyTypes);
        return propose(state, sender, message, types.keySet(), types, null, generation);
    }

    public ChangeImpactAnalyzer impactAnalyzer(String taskId) {
        return store.impactAnalyzer(taskId);
    }

    public DecisionDependencyGraph graph(String taskId) {
        return log(TaskIds.from(taskId)).graph();
    }

    public SelectiveRenegotiation planRenegotiation(String taskId, UUID previous) {
        return SelectiveRenegotiation.plan(log(TaskIds.from(taskId)), previous);
    }

    public NegotiationSession renegotiate(AgentRuntimeState state, Agent sender, NegotiationMessage message,
                                          UUID previous) {
        return renegotiate(state, sender, message, previous, null);
    }

    public NegotiationSession renegotiate(AgentRuntimeState state, Agent sender, NegotiationMessage message,
                                          UUID previous, Generation generation) {
        if (message.type() != NegotiationMessageType.PROPOSAL) {
            throw new IllegalArgumentException("Renegotiation requires a fresh proposal");
        }
        var plan = SelectiveRenegotiation.plan(log(state.taskId()), previous);
        return propose(state, sender, message, plan.inputs(), plan.dependencyTypes(), previous, generation);
    }

    private NegotiationLog log(UUID task) {
        return new NegotiationLog(task, store.getEvents(task));
    }

    private NegotiationSession propose(AgentRuntimeState state, Agent sender, NegotiationMessage message,
                                       Set<String> resourceIds, Map<String, DependencyType> types, UUID replaces, Generation generation) {
        authorize(sender, message);
        if (message.type() != NegotiationMessageType.PROPOSAL
                && message.type() != NegotiationMessageType.COUNTER_PROPOSAL) {
            throw new IllegalArgumentException("Only proposals can declare decision dependencies");
        }
        if (resourceIds.isEmpty()) {
            throw new IllegalArgumentException("Declare at least one decision dependency");
        }
        if (resourceIds.stream().anyMatch(key -> key.length() > 255)) {
            throw new IllegalArgumentException("Decision dependency IDs cannot exceed 255 characters");
        }
        var graph = resourceIds.stream().anyMatch(key -> key.startsWith("decision:"))
                ? log(state.taskId()).graph() : null;
        var dependencies = resourceIds.stream().sorted().map(key -> {
            if (key.startsWith("decision:")) {
                var parent = graph.require(UUID.fromString(key.substring("decision:".length()))).reference();
                if (!key.equals(parent.resourceId()) || parent.version() > state.agentState().version()) {
                    throw new IllegalArgumentException("Decision unavailable at proposal time");
                }
                return parent;
            }
            var dep = state.resources().get(key);
            if (dep == null || !key.equals(dep.resourceId()) || !state.sharedContext().containsKey(key)) {
                throw new IllegalArgumentException("Unknown decision dependency " + key);
            }
            return dep;
        }).toList();
        var snapshot = new ContextSnapshot(message.messageId(), state.taskId(), state.agentState().version(),
                sender.getName(), dependencies, message.createdAt());
        return process(state.taskId(), message.negotiationId(), message, new Declaration(snapshot, types, replaces, generation));
    }

    private void authorize(Agent sender, NegotiationMessage message) {
        Objects.requireNonNull(message);
        if (!agents.isRegistered(sender) || !sender.getName().equals(message.senderAgentId())
                || !authority.permits(sender, message)) {
            throw new SecurityException("Agent is not authorized to send this message");
        }
    }

    /** Read the decision's validity at the latest committed task version without changing the stream. */
    public DecisionStatus decisionValidity(String taskId, UUID decisionId) {
        var task = TaskIds.from(taskId);
        var log = log(task);
        var id = log.negotiationFor(decisionId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown decision " + decisionId));
        return log.replay(id).decisionValidity();
    }

    /** Checking a session also commits any overdue timeout, including after a restart. */
    public NegotiationSession session(String taskId, UUID negotiationId) {
        return process(TaskIds.from(taskId), Objects.requireNonNull(negotiationId), null, Declaration.NONE);
    }

    /** A host scheduler can sweep idle sessions without waiting for another agent to send a message. */
    public void expireDue(String taskId) {
        var task = TaskIds.from(taskId);
        var log = log(task);
        for (var id : log.dueAt(clock.instant())) {
            process(task, id, null, Declaration.NONE);
        }
    }

    private NegotiationSession process(UUID task, UUID id, NegotiationMessage message,
                                       Declaration inputs) {
        for (int attempt = 0; ; attempt++) {
            var log = log(task);
            var current = log.replay(id);
            var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            boolean duplicate = message != null && log.alreadyRecorded(message, inputs);
            try {
                if (current != null && current.expiredAt(now)) {
                    return close(log, current, Cause.TIMEOUT, now);
                }
                if (message == null || duplicate) {
                    if (current == null) {
                        throw new IllegalArgumentException("Unknown negotiation " + id);
                    }
                    return current;
                }
                var target = current == null ? inputs.replaces() : log.replacementTarget(id);
                if (target != null) {
                    var graph = log.graph();
                    if (!graph.require(target).participants().contains(message.senderAgentId())) {
                        throw new SecurityException("Sender was not an author or voter in the accepted round");
                    }
                    if (graph.nodes().values().stream().anyMatch(node -> target.equals(node.replaces()))) {
                        throw new IllegalStateException("Decision has already been replaced");
                    }
                }
                return apply(log, current, message, inputs, now);
            } catch (ConcurrencyConflictException conflict) {
                if (attempt >= MAX_CONFLICT_RETRIES) {
                    throw conflict;
                }
                // A concurrent vote, timeout or duplicate may have won. Revalidate against the new history.
            }
        }
    }

    private NegotiationSession apply(NegotiationLog log, NegotiationSession current,
                                     NegotiationMessage message, Declaration inputs, Instant now) {
        var declaration = inputs.snapshot();
        if (current == null) {
            if (log.negotiationFor(message.decisionId()).isPresent()) {
                throw new IllegalStateException("The decision already has a negotiation");
            }
        } else if (current.status() != Status.OPEN) {
            throw new IllegalStateException("The negotiation is closed");
        }
        List<NegotiationMessage> previous = current == null ? List.of() : current.messages();
        NegotiationProtocol.validate(previous, message);
        var limits = current == null ? budget : current.budget();
        if (message.round() > limits.maxRounds()) {
            return close(log, current, Cause.ROUND_LIMIT, now);
        }
        var priorSnapshot = current == null ? null : current.decisionSnapshot();
        var snapshot = declaration == null ? priorSnapshot : declaration;
        var changed = declaration == null && current != null ? current.changedResources() : log.changedResources(snapshot);
        NegotiationProtocol.validateDependencies(message.type(), priorSnapshot, declaration, changed);

        long used = current == null ? 0 : current.tokensUsed();
        long cost = tokenCounter.applyAsLong(message);
        if (cost < 1) {
            throw new IllegalArgumentException("Message cost must be positive");
        }
        if (cost > limits.maxTokens() - used) {
            if (current == null) {
                throw new IllegalArgumentException("Proposal exceeds the token budget");
            }
            return close(log, current, Cause.TOKEN_LIMIT, now);
        }

        var messages = new ArrayList<>(previous);
        messages.add(message);
        var status = switch (message.type()) {
            case REJECTION -> Status.REJECTED;
            case ESCALATION -> Status.ESCALATED;
            case ACCEPTANCE -> consensus.reached(messages.stream()
                    .filter(item -> item.round() == message.round()).toList()) ? Status.ACCEPTED : Status.OPEN;
            default -> Status.OPEN;
        };
        var next = new NegotiationSession(log.taskId(), message.negotiationId(), message.decisionId(),
                limits, current == null ? now : current.startedAt(), used + cost, messages, status, null,
                snapshot, changed, false);
        if (status == Status.OPEN && next.tokensUsed() == limits.maxTokens()) {
            next = resolve(next, Cause.TOKEN_LIMIT);
        }
        log.append(store, next, message, now, inputs);
        return next;
    }

    private NegotiationSession close(NegotiationLog log, NegotiationSession current, Cause cause, Instant now) {
        var closed = resolve(current, cause);
        log.append(store, closed, null, now, Declaration.NONE);
        return closed;
    }

    private NegotiationSession resolve(NegotiationSession session, Cause cause) {
        var status = resolver.resolve(session, cause);
        if (status != Status.REJECTED && status != Status.ESCALATED) {
            throw new IllegalStateException("Budget exhaustion must reject or escalate the decision");
        }
        return new NegotiationSession(session.taskId(), session.negotiationId(), session.decisionId(),
                session.budget(), session.startedAt(), session.tokensUsed(), session.messages(), status, cause,
                session.decisionSnapshot(), session.changedResources(), false);
    }

    // Local agents have no model tokenizer. Charge one unit per UTF-8 byte of argument and references.
    private static long estimateTokens(NegotiationMessage message) {
        long bytes = message.argument().getBytes(StandardCharsets.UTF_8).length;
        for (String reference : message.evidenceReferences()) {
            bytes += reference.getBytes(StandardCharsets.UTF_8).length;
        }
        return bytes;
    }
}
