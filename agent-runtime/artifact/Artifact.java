package artifact;

import com.fasterxml.jackson.databind.ObjectMapper;
import domain.AgentEvent;
import java.util.Objects;
import java.util.UUID;

/** A logical name is scoped to one task. Shared context holds only metadata. */
public record Artifact(UUID taskId, String name, ArtifactType type, ArtifactReference reference) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static Artifact fromEvent(AgentEvent event) {
        var artifact = JSON.convertValue(event.payload().required("artifact"), Artifact.class);
        if (!event.taskId().equals(artifact.taskId())) {
            throw new IllegalStateException("Artifact belongs to a different task");
        }
        return artifact;
    }

    public Artifact {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(reference, "reference");
        resourceId(name);
    }

    public static String resourceId(String name) {
        if (name == null || name.isBlank() || name.length() > 255 || name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Expected a nonblank artifact name of at most 255 characters");
        }
        return "artifact:" + name;
    }
}
