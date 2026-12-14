package reasoning.domain;

import java.time.Duration;

public record ReasoningBudget(Usage limit, int maxDepth, int iterations, int branching, int beamWidth,
                              Duration duration) {
    public ReasoningBudget {
        if (limit == null || maxDepth < 0 || iterations < 1 || branching < 1 || beamWidth < 1 ||
                !duration.isPositive()) throw new IllegalArgumentException("Invalid search limits");
    }

    /** Fixed-point currency. Each provider receives an enforceable ceiling. */
    public record Usage(long input, long output, long micros, long llmCalls, long toolCalls) {
        public static final Usage ZERO = new Usage(0,0,0,0,0);

        public Usage {
            if (input < 0 || output < 0 || micros < 0 || llmCalls < 0 || toolCalls < 0)
                throw new IllegalArgumentException("Negative usage");
        }
        public boolean covers(Usage x) {
            return input >= x.input && output >= x.output && micros >= x.micros &&
                    llmCalls >= x.llmCalls && toolCalls >= x.toolCalls;
        }
        public Usage minus(Usage x) {
            return new Usage(input-x.input, output-x.output, micros-x.micros, llmCalls-x.llmCalls, toolCalls-x.toolCalls);
        }
        public Usage plus(Usage x) {
            return new Usage(Math.addExact(input,x.input), Math.addExact(output,x.output), Math.addExact(micros,x.micros),
                    Math.addExact(llmCalls,x.llmCalls), Math.addExact(toolCalls,x.toolCalls));
        }
    }
}
