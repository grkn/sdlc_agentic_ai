package recovery.planning;

import classifier.FailureType;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import static recovery.planning.RecoveryPlan.Action;

/** Canonical DAG hashes exclude action IDs, insertion order, receipts and plan version. */
public record PlanFingerprints(String strategy, String context) {
    public static PlanFingerprints of(Map<UUID, Action> actions) {
        var children = new HashMap<UUID, List<UUID>>();
        var remaining = new HashMap<UUID, Integer>();
        var queue = new ArrayDeque<UUID>();
        for (var action : actions.values()) {
            remaining.put(action.id(), action.prerequisites().size());
            if (action.prerequisites().isEmpty()) queue.add(action.id());
            for (var parent : action.prerequisites())
                children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(action.id());
        }
        var strategies = new HashMap<UUID, String>();
        var contexts = new HashMap<UUID, String>();
        var assigned = new ArrayList<String>();
        while (!queue.isEmpty()) {
            var id = queue.remove();
            var a = actions.get(id);
            var parents = a.prerequisites().stream().map(strategies::get).sorted().toList();
            var strategy = hash("node-v1", a.kind().name(), normalize(a.strategy()), hash(parents.toArray(String[]::new)));
            strategies.put(id, strategy);
            var inputs = a.prerequisites().stream().map(contexts::get).sorted().toArray(String[]::new);
            contexts.put(id, hash("context-v1", a.subject().toString(), a.inputVersion(), a.severity().name(), hash(inputs)));
            assigned.add(hash(strategy, a.subject().toString()));
            for (var child : children.getOrDefault(id, List.of()))
                if (remaining.merge(child, -1, Integer::sum) == 0) queue.add(child);
        }
        if (strategies.size() != actions.size()) throw new IllegalArgumentException("Recovery cycle or missing prerequisite");
        return new PlanFingerprints(hash(assigned.stream().sorted().toArray(String[]::new)),
                hash(contexts.values().stream().sorted().toArray(String[]::new)));
    }

    public static String failure(FailureType type, Action action, String diagnostic) {
        var stable = normalize(diagnostic)
                .replaceAll("\\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\b", "<uuid>")
                .replaceAll("\\b\\d{4}-\\d\\d-\\d\\dt\\d\\d:\\d\\d:\\d\\d(?:\\.\\d+)?z\\b", "<time>");
        return hash("failure-v1", type.name(), action.kind().name(), stable);
    }

    private static String normalize(String value) {
        return value.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static String hash(String... fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var field : fields) {
                var bytes = field.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
