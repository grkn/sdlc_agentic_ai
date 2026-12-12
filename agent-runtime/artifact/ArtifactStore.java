package artifact;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.UUID;

/** Binary storage only. ArtifactManager owns versioning, hashing and event publication. */
public interface ArtifactStore extends AutoCloseable {
    String bucket();

    void put(UUID key, Path source, String contentType) throws IOException;

    InputStream open(UUID key) throws IOException;

    /** Remove an unpublished upload after a confirmed stream conflict. */
    void discard(UUID key) throws IOException;

    @Override
    default void close() throws IOException {}

    static ArtifactStore configured() {
        return switch (System.getenv().getOrDefault("ARTIFACT_STORE", "local")) {
            case "local" -> new LocalArtifactStore(Path.of(System.getenv().getOrDefault("ARTIFACT_DIR", "data/artifacts")));
            case "minio" -> MinioArtifactStore.fromEnvironment();
            default -> throw new IllegalArgumentException("ARTIFACT_STORE must be local or minio");
        };
    }
}
