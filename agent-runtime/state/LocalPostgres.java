package state;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A persistent local cluster owned by one CLI process at a time. */
public final class LocalPostgres {
    private LocalPostgres() {}

    public static EmbeddedPostgres start(Path directory) throws IOException {
        Path data = directory.toAbsolutePath().normalize();
        if (Files.isRegularFile(data)) {
            throw new IllegalArgumentException("Expected a dedicated PostgreSQL directory, found a file: " + data);
        }
        Files.createDirectories(data);
        return EmbeddedPostgres.builder()
                .setDataDirectory(data)
                .setCleanDataDirectory(false)
                .setLocaleConfig("locale", "C")
                .setServerConfig("listen_addresses", "127.0.0.1")
                .setServerConfig("fsync", "on")
                .setServerConfig("synchronous_commit", "on")
                .start();
    }
}
