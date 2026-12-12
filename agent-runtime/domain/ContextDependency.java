package domain;

public record ContextDependency(
        String resourceId,
        long version,
        String contentHash
) {
    public ContextDependency {
        if (resourceId == null || resourceId.isBlank() || version < 0 || contentHash == null || contentHash.isBlank()) {
            throw new IllegalArgumentException("A dependency requires a resource ID, version and content hash");
        }
    }
}
