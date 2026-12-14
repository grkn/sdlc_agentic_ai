package reasoning.persistence;

import java.util.*;
import recovery.Journal;
import reasoning.domain.ReasoningHistory;

public record ReasoningHistoryRepository(Journal journal) {
    public List<ReasoningHistory> load(UUID session) {
        return journal.all(ReasoningHistory.class).filter(h -> h.sessionId().equals(session)).toList();
    }
    public void append(ReasoningHistory item) {
        journal.put(Journal.key("reasoning-history/" + item.sessionId() + "/" + item.attempt()),
                item.duplicateOf() == null ? "REASONING_OBSERVED" : "DUPLICATE_DETECTED",item);
    }
}
