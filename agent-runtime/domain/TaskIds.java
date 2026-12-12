package domain;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Keep existing CLI task names addressable while storing canonical UUIDs. */
public final class TaskIds {
    private TaskIds() {}

    public static UUID from(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Task ID is required");
        }
        if (name.length() == 36) {
            try {
                UUID id = UUID.fromString(name);
                if (id.toString().equalsIgnoreCase(name)) {
                    return id;
                }
            } catch (IllegalArgumentException ignored) {
                // A 36-character task name need not be a UUID.
            }
        }
        return UUID.nameUUIDFromBytes(("sdlc-task:" + name).getBytes(StandardCharsets.UTF_8));
    }
}
