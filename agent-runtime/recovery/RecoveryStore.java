package recovery;

import java.util.List;
import java.util.UUID;
import java.util.Optional;

public interface RecoveryStore {
    List<Journal.Entry> history(UUID project);
    Optional<UUID> projectOf(UUID task);
    void commit(UUID project, long expectedRevision, List<Journal.Entry> changes);
}
