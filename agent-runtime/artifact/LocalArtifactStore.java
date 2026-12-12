package artifact;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

public final class LocalArtifactStore implements ArtifactStore {
    private final Path root;

    public LocalArtifactStore(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    @Override
    public String bucket() {
        return "local";
    }

    @Override
    public void put(UUID key, Path source, String contentType) throws IOException {
        Files.createDirectories(root);
        Path destination = root.resolve(key.toString());
        var file = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW);
        try (file) {
            Files.copy(source, file);
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(destination);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    @Override
    public InputStream open(UUID key) throws IOException {
        return Files.newInputStream(root.resolve(key.toString()), LinkOption.NOFOLLOW_LINKS);
    }

    @Override
    public void discard(UUID key) throws IOException {
        Files.deleteIfExists(root.resolve(key.toString()));
    }
}
