package decision;

import java.time.Instant;
import java.util.UUID;

public record ResourceChangedEvent(
        UUID eventId,
        String resourceId,
        long previousVersion,
        long currentVersion,
        Instant occurredAt
) {}
