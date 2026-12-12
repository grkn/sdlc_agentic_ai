package artifact;

import agents.ArchitectAgent;
import context.ContextManager;
import domain.Action;
import domain.EventType;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import runtime.SdlcWorkflow;
import state.ConcurrencyConflictException;
import state.InMemoryEventStore;
import state.StateManager;

import static org.junit.jupiter.api.Assertions.*;

class ArtifactManagerTest {
    private final InMemoryEventStore events = new InMemoryEventStore();
    private final SdlcWorkflow workflow = new SdlcWorkflow(events);
    private final StateManager states = new StateManager(events);
    @TempDir Path root;
    private ArtifactManager manager;

    @BeforeEach
    void setup() {
        workflow.create("invoice", 90, 10, true);
        manager = workflow.artifacts(new LocalArtifactStore(root));
    }

    private Artifact save(String value) throws IOException {
        return manager.save("invoice", "spec", ArtifactType.REQUIREMENTS, "text/markdown",
                new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void immutableVersionsRemainAvailableAfterReplayWithoutEmbeddingTheBody() throws IOException {
        var original = save("First private document");
        assertEquals(original, save("First private document"));
        var revised = save("Updated private document");
        assertEquals(3, events.getEvents("invoice").size());
        assertFalse(events.getEvents("invoice").toString().contains("private document"));
        assertEquals(original.reference().artifactId(), revised.reference().artifactId());
        assertNotEquals(original.reference().objectKey(), revised.reference().objectKey());
        assertEquals(2, revised.reference().version());
        var fresh = new SdlcWorkflow(events).artifacts(new LocalArtifactStore(root));
        assertEquals(revised, fresh.latest("invoice", "spec"));
        assertEquals(java.util.List.of(original, revised), fresh.history("invoice"));
        var output = new ByteArrayOutputStream();
        fresh.download("invoice", "spec", 1, output);
        assertEquals("First private document", output.toString(StandardCharsets.UTF_8));
        workflow.create("other", 1, 2, false);
        assertThrows(IllegalArgumentException.class, () -> fresh.download("other", "spec", 1, output));
        assertThrows(IllegalArgumentException.class, () -> fresh.download("invoice", "spec", 3, output));
    }

    @Test
    void replayPreservesPendingWorkAndInvalidatesOnlyTrackedDependencies() throws IOException {
        workflow.step("invoice");
        workflow.step("invoice");
        var pending = workflow.step("invoice");
        var first = save("Version one");
        var state = workflow.load("invoice");
        assertEquals(pending.lastEvent(), state.lastEvent());
        var architect = new ArchitectAgent();
        var inputs = new ContextManager.Inputs(state, architect, Action.DESIGN);
        assertEquals(first, inputs.get("artifact:spec"));
        var snapshot = inputs.snapshot().orElseThrow();
        assertEquals(first.reference().contentHash(), state.resources().get("artifact:spec").contentHash());
        manager.save("invoice", "summary", ArtifactType.LLM_OUTPUT, "text/plain", InputStream.nullInputStream());
        assertTrue(ContextManager.canReuse(snapshot, workflow.load("invoice"), architect, Action.DESIGN));
        save("Version two");
        assertFalse(ContextManager.canReuse(snapshot, workflow.load("invoice"), architect, Action.DESIGN));
        assertThrows(IllegalArgumentException.class,
                () -> states.updateResources(states.load("invoice"), Map.of("artifact:spec", "fake")));
        assertEquals(EventType.TEST_PASSED, workflow.run("invoice").lastEvent().type());
    }

    @Test
    void detectsSameLengthCorruptionAndMissingContent() throws IOException {
        var saved = save("test");
        var file = root.resolve(saved.reference().objectKey());
        Files.writeString(file, "xxxx");
        assertThrows(IOException.class, () -> manager.download("invoice", "spec", 1, OutputStream.nullOutputStream()));
        Files.delete(file);
        assertThrows(IOException.class, () -> manager.download("invoice", "spec", 1, OutputStream.nullOutputStream()));
        assertEquals(saved, manager.latest("invoice", "spec"));
    }

    @Test
    void failureToStoreContentLeavesNoReference() throws IOException {
        Path file = Files.createFile(root.resolve("not-a-directory"));
        manager = workflow.artifacts(new LocalArtifactStore(file));
        assertThrows(IOException.class, () -> save("invalid"));
        assertTrue(manager.history("invoice").isEmpty());
        assertEquals(1, states.load("invoice").agentState().version());
    }

    @Test
    void staleWriterDiscardsOnlyItsOwnObject() throws IOException {
        var first = save("Keep this");
        var delegate = new LocalArtifactStore(root);
        var racing = workflow.artifacts(new ArtifactStore() {
            public String bucket() { return delegate.bucket(); }
            public InputStream open(UUID key) throws IOException { return delegate.open(key); }
            public void discard(UUID key) throws IOException { delegate.discard(key); }
            public void put(UUID key, Path data, String contentType) throws IOException {
                delegate.put(key, data, contentType);
                save("Winner");
            }
        });
        assertThrows(ConcurrencyConflictException.class, () -> racing.save("invoice", "spec",
                ArtifactType.REQUIREMENTS, "text/markdown", InputStream.nullInputStream()));
        assertEquals(2, manager.history("invoice").size());
        try (var files = Files.list(root)) {
            assertEquals(2, files.count());
        }
        assertTrue(Files.exists(root.resolve(first.reference().objectKey())));
        var output = new ByteArrayOutputStream();
        manager.download("invoice", "spec", 2, output);
        assertEquals("Winner", output.toString(StandardCharsets.UTF_8));
    }

    @Test
    void userSuppliedNamesAreNeverResolvedAsFilePaths() throws IOException {
        var saved = manager.save("invoice", "../outside.txt", ArtifactType.SOURCE_CODE, "text/plain",
                InputStream.nullInputStream());
        assertEquals(0, saved.reference().size());
        assertTrue(Files.isRegularFile(root.resolve(saved.reference().objectKey())));
        assertThrows(IllegalArgumentException.class, () -> new ArtifactReference(UUID.randomUUID(), "local",
                "../outside.txt", saved.reference().contentHash(), "text/plain", 0, 1));
    }
}
