package recovery.planning;

import dev.langchain4j.model.embedding.onnx.allminilml6v2q.AllMiniLmL6V2QuantizedEmbeddingModel;
import java.text.Normalizer;
import java.util.*;

/** The planner filters candidates by structural context before applying this scorer. */
public final class SemanticStrategySimilarity {
    public static final String MODEL = "all-MiniLM-L6-v2-q:1.24.1-beta34:nfkc-v1";
    public static final int DIMENSIONS = 384;
    private SemanticStrategySimilarity() {}

    private static final class Local {
        static final AllMiniLmL6V2QuantizedEmbeddingModel MODEL =
                new AllMiniLmL6V2QuantizedEmbeddingModel(Runnable::run);
    }

    public record Match(double lexical, double cosine, boolean equivalent) {
        public double score() { return 0.85 * cosine + 0.15 * lexical; }
    }

    public static String canonical(String strategy) {
        return Normalizer.normalize(strategy, Normalizer.Form.NFKC).strip()
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    public static float[] embed(String text) {
        var vector = Local.MODEL.embed(canonical(text)).content().vector();
        if (vector.length != DIMENSIONS) throw new IllegalStateException("Unexpected embedding dimension");
        double norm = 0;
        for (var value : vector) norm += (double) value * value;
        if (!Double.isFinite(norm) || norm == 0) throw new IllegalStateException("Invalid embedding");
        return vector;
    }

    public static double cosine(float[] x, float[] y) {
        if (x.length != y.length) throw new IllegalArgumentException("Incompatible embeddings");
        double dot = 0, a = 0, b = 0;
        for (int i = 0; i < x.length; i++) {
            dot += (double) x[i] * y[i];
            a += (double) x[i] * x[i];
            b += (double) y[i] * y[i];
        }
        return dot / Math.sqrt(a * b);
    }

    public static Match compare(String left, String right) {
        if (canonical(left).equals(canonical(right))) return new Match(1,1,true);
        return compare(left, right, cosine(embed(left), embed(right)));
    }

    public static Match compare(String left, String right, double similarity) {
        if (!Double.isFinite(similarity)) throw new IllegalArgumentException("Invalid cosine similarity");
        var a = canonical(left);
        var b = canonical(right);
        var words = tokens(a);
        var other = tokens(b);
        int sum = words.size() + other.size();
        words.retainAll(other);
        return new Match(sum == 0 ? 0 : 2.0 * words.size() / sum,
                Math.clamp(similarity, -1.0, 1.0), a.equals(b));
    }

    private static Set<String> tokens(String value) {
        var tokens = new HashSet<>(Arrays.asList(value.split("[^\\p{L}\\p{N}]+")));
        tokens.remove("");
        return tokens;
    }
}
