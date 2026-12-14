package reasoning.persistence;

import recovery.Journal;
import java.util.UUID;
import reasoning.domain.ReasoningSession;

public record ReasoningSessionRepository(Journal journal) {
    public void create(ReasoningSession session) {
        if (journal.version(session.id()) != 0) throw new IllegalArgumentException("Session ID already used");
        journal.put(session.id(),"REASONING_STARTED",session);
    }
    public ReasoningSession load(UUID id) { return journal.require(id,ReasoningSession.class); }
}
