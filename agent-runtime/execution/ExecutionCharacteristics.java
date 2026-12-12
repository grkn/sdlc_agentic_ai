package execution;

public record ExecutionCharacteristics(Reversibility reversibility, boolean supportsCancellation,
                                       boolean supportsCompensation, boolean supportsReconciliation) {
    public enum Reversibility { REVERSIBLE, PARTIALLY_REVERSIBLE, IRREVERSIBLE, UNKNOWN }
    public ExecutionCharacteristics {
        java.util.Objects.requireNonNull(reversibility);
    }
}
