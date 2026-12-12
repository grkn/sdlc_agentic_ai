package artifact;

import com.sun.net.httpserver.HttpServer;
import io.minio.MinioClient;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import runtime.SdlcWorkflow;
import state.InMemoryEventStore;

import static org.junit.jupiter.api.Assertions.*;

class MinioArtifactStoreTest {
    @Test
    void sdkSignsRequestsAndRoundTripsDataThroughTheConfiguredBucket() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var object = new AtomicReference<byte[]>();
        var path = new AtomicReference<String>();
        var contentType = new AtomicReference<String>();
        server.createContext("/", exchange -> {
            try (exchange) {
                String key = exchange.getRequestURI().getPath();
                if (exchange.getRequestHeaders().getFirst("Authorization") == null) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                exchange.getResponseHeaders().set("ETag", "\"test-etag\"");
                if ("PUT".equals(exchange.getRequestMethod())) {
                    path.set(key);
                    object.set(exchange.getRequestBody().readAllBytes());
                    contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                    exchange.sendResponseHeaders(200, -1);
                } else if (key.equals(path.get()) && "GET".equals(exchange.getRequestMethod())) {
                    exchange.getResponseHeaders().set("Content-Type", contentType.get());
                    exchange.sendResponseHeaders(200, object.get().length);
                    exchange.getResponseBody().write(object.get());
                } else if (key.equals(path.get()) && "DELETE".equals(exchange.getRequestMethod())) {
                    object.set(null);
                    exchange.sendResponseHeaders(204, -1);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        server.start();
        try (var adapter = new MinioArtifactStore(MinioClient.builder()
                .endpoint("http://127.0.0.1:" + server.getAddress().getPort())
                .region("us-east-1").credentials("test-access", "test-secret").build(), "agent-artifacts")) {
            var workflow = new SdlcWorkflow(new InMemoryEventStore());
            workflow.create("example", 1, 2, false);
            var manager = workflow.artifacts(adapter);
            byte[] data = "A generated document".getBytes(StandardCharsets.UTF_8);
            var item = manager.save("example", "doc", ArtifactType.DOCUMENT, "text/plain", new ByteArrayInputStream(data));
            assertEquals("/agent-artifacts/" + item.reference().objectKey(), path.get());
            assertEquals("text/plain", contentType.get());
            assertArrayEquals(data, object.get());
            var output = new ByteArrayOutputStream();
            manager.download("example", "doc", 1, output);
            assertArrayEquals(data, output.toByteArray());
            adapter.discard(UUID.fromString(item.reference().objectKey()));
            assertNull(object.get());
            assertThrows(IOException.class, () -> adapter.open(UUID.randomUUID()));
        } finally {
            server.stop(0);
        }
    }
}
