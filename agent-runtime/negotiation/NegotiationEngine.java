package negotiation;

import agents.AgentRegistry;
import domain.Agent;
import domain.TaskIds;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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
        Objects.requireNonNull(message);
        if (!agents.isRegistered(sender) || !sender.getName().equals(message.senderAgentId())
                || !authority.permits(sender, message)) {
            throw new SecurityException("Agent is not authorized to send this message");
        }
        return process(TaskIds.from(taskId), message.negotiationId(), message);
    }

    /** Checking a session also commits any overdue timeout, including after a restart. */
    public NegotiationSession session(String taskId, UUID negotiationId) {
        return process(TaskIds.from(taskId), Objects.requireNonNull(negotiationId), null);
    }

    /** A host scheduler can sweep idle sessions without waiting for another agent to send a message. */
    public void expireDue(String taskId) {
        var task = TaskIds.from(taskId);
        var log = new NegotiationLog(task, store.getEvents(task));
        for (var id : log.dueAt(clock.instant())) {
            process(task, id, null);
        }
    }

    private NegotiationSession process(UUID task, UUID id, NegotiationMessage message) {
        for (int attempt = 0; ; attempt++) {
            var log = new NegotiationLog(task, store.getEvents(task));
            var current = log.replay(id);
            var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            boolean duplicate = message != null && log.alreadyRecorded(message);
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
                return apply(log, current, message, now);
            } catch (ConcurrencyConflictException conflict) {
                if (attempt >= MAX_CONFLICT_RETRIES) {
                    throw conflict;
                }
                // A concurrent vote, timeout or duplicate may have won. Revalidate against the new history.
            }
        }
    }

    private NegotiationSession apply(NegotiationLog log, NegotiationSession current,
                                     NegotiationMessage message, Instant now) {
        if (current == null) {
            log.validateOpening(message.decisionId());
        } else if (current.status() != Status.OPEN) {
            throw new IllegalStateException("The negotiation is closed");
        }
        List<NegotiationMessage> previous = current == null ? List.of() : current.messages();
        NegotiationProtocol.validate(previous, message);
        var limits = current == null ? budget : current.budget();
        if (message.round() > limits.maxRounds()) {
            return close(log, current, Cause.ROUND_LIMIT, now);
        }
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
                limits, current == null ? now : current.startedAt(), used + cost, messages, status, null);
        if (status == Status.OPEN && next.tokensUsed() == limits.maxTokens()) {
            next = resolve(next, Cause.TOKEN_LIMIT);
        }
        log.append(store, next, message, now);
        return next;
    }

    private NegotiationSession close(NegotiationLog log, NegotiationSession current, Cause cause, Instant now) {
        var closed = resolve(current, cause);
        log.append(store, closed, null, now);
        return closed;
    }

    private NegotiationSession resolve(NegotiationSession session, Cause cause) {
        var status = resolver.resolve(session, cause);
        if (status != Status.REJECTED && status != Status.ESCALATED) {
            throw new IllegalStateException("Budget exhaustion must reject or escalate the decision");
        }
        return new NegotiationSession(session.taskId(), session.negotiationId(), session.decisionId(),
                session.budget(), session.startedAt(), session.tokensUsed(), session.messages(), status, cause);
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
