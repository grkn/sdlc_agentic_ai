package artifact;

import java.util.Objects;
import java.util.UUID;

public record ArtifactReference(
        UUID artifactId,
        String bucket,
        String objectKey,
        String contentHash,
        String contentType,
        long size,
        long version
) {
    public ArtifactReference {
        Objects.requireNonNull(artifactId, "artifactId");
        if (bucket == null || bucket.isBlank() || objectKey == null
                || !UUID.fromString(objectKey).toString().equals(objectKey)
                || contentHash == null || !contentHash.matches("[0-9a-f]{64}") || version < 1 || size < 0) {
            throw new IllegalArgumentException("Invalid artifact reference");
        }
        validateContentType(contentType);
    }

    static void validateContentType(String value) {
        if (value == null || value.length() > 255 || !value.matches("[\\w.+-]+/[\\w.+-]+(?:;[ -~]+)?")) {
            throw new IllegalArgumentException("Expected a media type such as text/plain");
        }
    }
}
