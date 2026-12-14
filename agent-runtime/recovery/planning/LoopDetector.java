package recovery.planning;

import java.util.List;

public final class LoopDetector {
    public enum Signal { NONE, REPEATED_FAILURE, OSCILLATION }

    private LoopDetector() {}

    /** Input is the uninterrupted sequence of failure signatures for one action context. */
    public static Signal detect(List<String> failures) {
        int n = failures.size();
        if (n >= 3 && failures.get(n-1).equals(failures.get(n-2))
                && failures.get(n-1).equals(failures.get(n-3))) return Signal.REPEATED_FAILURE;
        for (int period = 2; period <= n / 2; period++) {
            if (failures.subList(n-period, n).equals(failures.subList(n-2*period, n-period)))
                return Signal.OSCILLATION;
        }
        return Signal.NONE;
    }
}
