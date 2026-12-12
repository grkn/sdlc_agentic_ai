package artifact;

import domain.EventType;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import state.ConcurrencyConflictException;
import state.StateManager;

public final class ArtifactManager {
    private final StateManager states;
    private final ArtifactStore store;

    public ArtifactManager(StateManager states, ArtifactStore store) {
        this.states = Objects.requireNonNull(states);
        this.store = Objects.requireNonNull(store);
    }

    /** The caller owns the input stream. Stage once to bound memory and hash exactly the uploaded bytes. */
    public Artifact save(String taskId, String name, ArtifactType type, String contentType, InputStream source)
            throws IOException {
        String resource = Artifact.resourceId(name);
        Objects.requireNonNull(type, "type");
        ArtifactReference.validateContentType(contentType);
        var state = states.load(taskId);
        if (state.lastEvent() == null) {
            throw new IllegalArgumentException("Unknown task " + taskId);
        }
        var previous = (Artifact) state.sharedContext().get(resource);
        var staged = Files.createTempFile("agent-artifact-", ".tmp");
        try {
            var digest = sha256();
            long size;
            try (var out = new DigestOutputStream(Files.newOutputStream(staged), digest)) {
                size = source.transferTo(out);
            }
            String hash = HexFormat.of().formatHex(digest.digest());
            var prior = previous == null ? null : previous.reference();
            if (prior != null && previous.type() == type && prior.contentType().equals(contentType)
                    && prior.bucket().equals(store.bucket()) && prior.contentHash().equals(hash)) {
                return previous;
            }

            UUID key = UUID.randomUUID();
            var reference = new ArtifactReference(prior == null ? UUID.randomUUID() : prior.artifactId(),
                    store.bucket(), key.toString(), hash, contentType, size, prior == null ? 1 : prior.version() + 1);
            var artifact = new Artifact(state.taskId(), name, type, reference);
            store.put(key, staged, contentType);
            try {
                states.append(state, EventType.ARTIFACT_STORED, Map.of("artifact", artifact));
            } catch (ConcurrencyConflictException conflict) {
                // A confirmed version mismatch means this unique key was never published.
                try {
                    store.discard(key);
                } catch (IOException cleanup) {
                    conflict.addSuppressed(cleanup);
                }
                throw conflict;
            }
            return artifact;
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    public List<Artifact> history(String taskId) {
        return states.artifactHistory(taskId);
    }

    public Artifact latest(String taskId, String name) {
        var value = states.load(taskId).sharedContext().get(Artifact.resourceId(name));
        if (value instanceof Artifact artifact) {
            return artifact;
        }
        throw new IllegalArgumentException("Unknown artifact " + name + " for task " + taskId);
    }

    /** The caller owns the output stream and must discard its contents if verification fails. */
    public void download(String taskId, String name, long version, OutputStream destination) throws IOException {
        var artifact = history(taskId).stream()
                .filter(item -> item.name().equals(name) && item.reference().version() == version)
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown artifact version " + version));
        var ref = artifact.reference();
        if (!store.bucket().equals(ref.bucket())) {
            throw new IOException("Configure the artifact store for bucket " + ref.bucket());
        }
        var digest = sha256();
        try (var input = store.open(UUID.fromString(ref.objectKey()))) {
            long size = input.transferTo(new DigestOutputStream(destination, digest));
            if (size != ref.size() || !HexFormat.of().formatHex(digest.digest()).equals(ref.contentHash())) {
                throw new IOException("Artifact size or SHA-256 mismatch for " + name);
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
