import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * PartitionRouter: routes chunked file operations to healthy chunk-storage nodes.
 *
 * Modes:
 *   - SCHED_MODE = "hash" (default) | "roundrobin"
 *     * hash: consistent by fileId across the healthy set
 *     * roundrobin: rotates across healthy nodes (optionally nudged by chunkIndex)
 *
 * Health:
 *   - Nodes are considered healthy if NodeRegistry has a recent heartbeat.
 *   - ROUTER_STALE_MS (env) controls how long a heartbeat stays valid (default 30000).
 *
 * Nodes:
 *   - CHUNK_NODES="c2,c3" (comma-separated logical IDs)
 *
 * Topics:
 *   - chunkTopic(nodeId, op) -> "lb/chunks/<nodeId>/files/<op>"
 */
public class PartitionRouter {

    // ---------- Config ----------
    private static final List<String> CSN_NODES = parseNodes(
            Optional.ofNullable(System.getenv("CHUNK_NODES")).orElse("")
    );
    private static final String MODE = Optional.ofNullable(System.getenv("SCHED_MODE")).orElse("hash");
    private static final long STALE_MS = parseLongEnv("ROUTER_STALE_MS", 30_000L);

    // Round-robin cursor
    private static final AtomicInteger RR_CURSOR = new AtomicInteger(0);

    private static List<String> parseNodes(String s) {
        if (s == null || s.isBlank()) return List.of();
        String[] parts = s.split(",");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return Collections.unmodifiableList(out);
    }

    private static long parseLongEnv(String k, long def) {
        try {
            String v = System.getenv(k);
            if (v == null || v.isBlank()) return def;
            return Long.parseLong(v.trim());
        } catch (Exception ignore) {
            return def;
        }
    }

    /** Router enabled if CHUNK_NODES exists and is non-empty. */
    public static boolean chunkRoutingEnabled() {
        return !CSN_NODES.isEmpty();
    }

    // ---------------------------------------------------------------
    // Health-aware selection
    // ---------------------------------------------------------------
    private static List<String> healthyNodes() {
        if (CSN_NODES.isEmpty()) return List.of();
        final long now = System.currentTimeMillis();

        List<String> healthy = CSN_NODES.stream()
                .filter(id -> {
                    NodeRegistry.NodeInfo ni = NodeRegistry.get(id);
                    return ni != null && (now - ni.lastSeenMs) < STALE_MS;
                })
                .collect(Collectors.toList());

        if (healthy.isEmpty()) {
            System.err.println("[ROUTER] WARNING: No healthy chunk nodes available! CHUNK_NODES=" + CSN_NODES);
        }

        return healthy;
    }

    /** Public helper for diagnostics (e.g., admin API/logs). */
    public static List<String> healthyNodeIds() {
        return new ArrayList<>(healthyNodes());
    }

    /**
     * Select a chunk node for this operation.
     *
     * @param fileId     used by "hash" mode for consistency.
     * @param chunkIndex optional hint; when in "roundrobin" we still maintain a global cursor,
     *                   but if chunkIndex is present we bias the pick to keep chunks spread.
     * @return nodeId or null if none are healthy.
     */
    public static String pickChunkNode(long fileId, Integer chunkIndex) {
        List<String> nodes = healthyNodes();
        if (nodes.isEmpty()) return null;

        if ("roundrobin".equalsIgnoreCase(MODE)) {
            // If chunkIndex is provided, bias by it (stable spread). Otherwise global cursor.
            int base = (chunkIndex != null && chunkIndex >= 0)
                    ? chunkIndex
                    : RR_CURSOR.getAndIncrement();
            String pick = nodes.get(Math.floorMod(base, nodes.size()));
            System.out.println("[ROUTER] RR selected healthy=" + pick + " (n=" + nodes.size() + ")");
            return pick;
        }

        // default: consistent hash by fileId across current healthy set
        int idx = Math.floorMod(Long.hashCode(fileId), nodes.size());
        String pick = nodes.get(idx);
        System.out.println("[ROUTER] HASH selected healthy=" + pick + " (n=" + nodes.size() + ")");
        return pick;
    }

    /** Build MQTT topic for chunk-node operations. */
    public static String chunkTopic(String nodeId, String op) {
        if (nodeId == null || nodeId.isBlank())
            throw new IllegalArgumentException("nodeId is required");
        if (op == null || op.isBlank())
            throw new IllegalArgumentException("op is required");

        return "lb/chunks/" + nodeId + "/files/" + op.toLowerCase(Locale.ROOT);
    }
}