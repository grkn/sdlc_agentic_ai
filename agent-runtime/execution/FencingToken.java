package execution;

public record FencingToken(long value) {
    public FencingToken {
        if (value <= 0) throw new IllegalArgumentException("Fencing tokens must be positive");
    }
}
