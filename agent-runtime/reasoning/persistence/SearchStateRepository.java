package reasoning.persistence;

import recovery.Journal;
import java.util.UUID;
import reasoning.domain.SearchState;

public record SearchStateRepository(Journal journal) {
    private UUID key(UUID id) { return Journal.key("search/" + id); }
    public SearchState load(UUID id) { return journal.require(key(id),SearchState.class); }
    public void save(SearchState state, String event) { journal.put(key(state.session.id()),event,state); }
}
