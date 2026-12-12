package negotiation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import decision.DecisionDependencyGraph;
import decision.DependencyType;
import decision.DecisionProvenance;
import java.util.Map;
import decision.RevalidationEngine;
import domain.AgentEvent;
import domain.ContextSnapshot;
import domain.EventType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import negotiation.NegotiationSession.Status;
import state.EventStore;

/** A single read of the task stream, used for both validation and the expected append version. */
record NegotiationLog(UUID taskId, List<AgentEvent> stream) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);

    record Declaration(ContextSnapshot snapshot, Map<String, DependencyType> types, UUID replaces, DecisionProvenance.Generation generation) {
        static final Declaration NONE = new Declaration(null, Map.of(), null, null);
    }

    private record Entry(UUID negotiationId, NegotiationMessage message, NegotiationBudget budget,
                         long tokensUsed, Status status, ConflictResolver.Cause cause,
                         ContextSnapshot decisionSnapshot, UUID replaces, Map<String, DependencyType> dependencyTypes,
                         DecisionProvenance.Generation generation, DecisionProvenance provenance) {}

    NegotiationLog {
        if (stream.isEmpty() || stream.getFirst().type() != EventType.TASK_CREATED) {
            throw new IllegalArgumentException("Unknown task " + taskId);
        }
    }

    Optional<UUID> negotiationFor(UUID decisionId) {
        for (var event : stream) {
            if (event.type() == EventType.NEGOTIATION_MESSAGE
                    && decisionId.toString().equals(event.payload().path("message").path("decisionId").asText())) {
                return Optional.of(JSON.convertValue(event.payload(), Entry.class).negotiationId());
            }
        }
        return Optional.empty();
    }

    List<String> changedResources(ContextSnapshot snapshot) {
        return snapshot == null ? List.of() : RevalidationEngine.replay(taskId, stream)
                .changed(snapshot, taskId, stream.getLast().sequence());
    }

    UUID replacementTarget(UUID negotiationId) {
        for (var event : stream) {
            if (event.type() == EventType.NEGOTIATION_MESSAGE
                    && negotiationId.toString().equals(event.payload().path("negotiationId").asText())) {
                return JSON.convertValue(event.payload(), Entry.class).replaces();
            }
        }
        return null;
    }

    DecisionDependencyGraph graph() {
        return DecisionDependencyGraph.replay(stream);
    }

    boolean alreadyRecorded(NegotiationMessage message, Declaration inputs) {
        var declaration = inputs.snapshot();
        for (var event : stream) {
            if (event.eventId().equals(message.messageId())) {
                if (event.type() == EventType.NEGOTIATION_MESSAGE) {
                    var entry = JSON.convertValue(event.payload(), Entry.class);
                    // Reading the task again advances the stream version even if the declared inputs are identical.
                    var saved = entry.decisionSnapshot();
                    boolean sameInputs = saved == null ? declaration == null
                            : declaration != null && saved.dependencies().equals(declaration.dependencies());
                    if (message.equals(entry.message()) && sameInputs
                            && inputs.types().equals(entry.dependencyTypes() == null ? Map.of() : entry.dependencyTypes())
                            && java.util.Objects.equals(inputs.generation(), entry.generation())
                            && java.util.Objects.equals(inputs.replaces(), entry.replaces())) {
                        return true;
                    }
                }
                throw new IllegalArgumentException("Message ID already used with different content");
            }
        }
        return false;
    }

    Set<UUID> dueAt(Instant now) {
        var due = new HashSet<UUID>();
        for (var event : stream) {
            if (!event.type().negotiationEvent()) {
                continue;
            }
            var entry = JSON.convertValue(event.payload(), Entry.class);
            if (entry.status() != Status.OPEN) {
                due.remove(entry.negotiationId());
            } else if (entry.message().type() == NegotiationMessageType.PROPOSAL
                    && Duration.between(event.occurredAt(), now).compareTo(entry.budget().maxDuration()) >= 0) {
                due.add(entry.negotiationId());
            }
        }
        return due;
    }

    NegotiationSession replay(UUID negotiationId) {
        List<NegotiationMessage> messages = new ArrayList<>();
        Instant startedAt = null;
        Entry last = null;
        ContextSnapshot snapshot = null;
        for (var event : stream) {
            if (!event.type().negotiationEvent()) {
                continue;
            }
            var data = event.payload();
            if (!negotiationId.toString().equals(data.path("negotiationId").asText())) {
                continue;
            }
            if (event.schemaVersion() != AgentEvent.CURRENT_SCHEMA_VERSION) {
                throw new IllegalStateException("Unsupported negotiation event schema " + event.schemaVersion());
            }
            last = JSON.convertValue(data, Entry.class);
            if (startedAt == null) {
                startedAt = event.occurredAt();
            }
            if (event.type() == EventType.NEGOTIATION_MESSAGE) {
                if (last.decisionSnapshot() != null) {
                    snapshot = last.decisionSnapshot();
                    if (!snapshot.contextId().equals(last.message().messageId())
                            || !snapshot.agentId().equals(last.message().senderAgentId())
                            || snapshot.stateVersion() >= event.sequence()) {
                        throw new IllegalStateException("Invalid negotiation snapshot for " + event.eventId());
                    }
                }
                messages.add(last.message());
            }
        }
        if (last == null) {
            return null;
        }
        return new NegotiationSession(taskId, negotiationId, messages.getFirst().decisionId(), last.budget(),
                startedAt, last.tokensUsed(), messages, last.status(), last.cause(), snapshot, changedResources(snapshot),
                last.status() == NegotiationSession.Status.ACCEPTED && graph().nodes().values().stream()
                        .anyMatch(node -> messages.getFirst().decisionId().equals(node.replaces())));
    }

    void append(EventStore store, NegotiationSession session, NegotiationMessage message, Instant now, Declaration inputs) {
        long version = stream.getLast().sequence();
        var type = message == null ? EventType.NEGOTIATION_CLOSED : EventType.NEGOTIATION_MESSAGE;
        var id = message == null ? UUID.randomUUID() : message.messageId();
        DecisionProvenance provenance = null;
        if (session.status() == Status.ACCEPTED) {
            var proposalId = session.messages().stream().filter(m -> m.round() == session.round()).findFirst().orElseThrow().messageId();
            var proposal = stream.stream().filter(e -> e.eventId().equals(proposalId)).findFirst().orElseThrow();
            var generation = JSON.convertValue(proposal.payload(), Entry.class).generation();
            var evidence = session.messages().stream().flatMap(m -> m.evidenceReferences().stream()).toList();
            provenance = DecisionProvenance.accepted(session.decisionId(), session.negotiationId(),
                    session.decisionSnapshot(), evidence, generation, now);
        }
        var data = new Entry(session.negotiationId(), message, session.budget(), session.tokensUsed(),
                session.status(), session.cause(), inputs.snapshot(), inputs.replaces(), inputs.types(), inputs.generation(), provenance);
        store.append(new AgentEvent(id, taskId, version + 1, type, AgentEvent.CURRENT_SCHEMA_VERSION,
                now, JSON.valueToTree(data)), version);
    }
}
