package artifact;

import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.UploadObjectArgs;
import io.minio.errors.MinioException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;

/** Uses an existing bucket. Closing this adapter closes its client. */
public final class MinioArtifactStore implements ArtifactStore {
    private final MinioClient client;
    private final String bucket;

    public MinioArtifactStore(MinioClient client, String bucket) {
        this.client = Objects.requireNonNull(client);
        if (bucket == null || bucket.isBlank() || bucket.equals("local")) {
            throw new IllegalArgumentException("Provide a MinIO bucket name other than the reserved name local");
        }
        this.bucket = bucket;
    }

    public static MinioArtifactStore fromEnvironment() {
        String bucket = required("MINIO_BUCKET");
        var builder = MinioClient.builder().endpoint(required("MINIO_ENDPOINT"))
                .credentials(required("MINIO_ACCESS_KEY"), required("MINIO_SECRET_KEY"));
        return new MinioArtifactStore(builder.build(), bucket);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing environment variable " + name);
        }
        return value;
    }

    @Override
    public String bucket() {
        return bucket;
    }

    @Override
    public void put(UUID key, Path source, String contentType) throws IOException {
        try {
            client.uploadObject(UploadObjectArgs.builder().bucket(bucket).object(key.toString())
                    .filename(source.toString()).contentType(contentType).build());
        } catch (MinioException e) {
            throw new IOException("MinIO upload failed for " + key, e);
        }
    }

    @Override
    public InputStream open(UUID key) throws IOException {
        try {
            return client.getObject(GetObjectArgs.builder().bucket(bucket).object(key.toString()).build());
        } catch (MinioException e) {
            throw new IOException("MinIO download failed for " + key, e);
        }
    }

    @Override
    public void discard(UUID key) throws IOException {
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key.toString()).build());
        } catch (MinioException e) {
            throw new IOException("MinIO cleanup failed for " + key, e);
        }
    }

    @Override
    public void close() throws IOException {
        try {
            client.close();
        } catch (Exception e) {
            throw new IOException("Cannot close MinIO client", e);
        }
    }
}
