// NodeRegistry.java
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks storage nodes and their health/metrics.
 *
 * Health model:
 *  - A node is considered HEALTHY if:
 *      * we have seen it recently (now - lastSeenMs < STALE_MS), AND
 *      * it is not in backoff (now >= backoffUntilMs)
 *  - Failures increment failureCount, which triggers exponential backoff.
 *  - A success (heartbeat/probe ok) marks it UP, resets counters.
 */
public final class NodeRegistry {

    // ------------ Tunables ------------
    /** Node is stale if no heartbeat/probe updated lastSeenMs for this long. */
    public static final long STALE_MS = 30_000L;

    /** Initial backoff after a failure. */
    private static final long BASE_BACKOFF_MS = 3_000L;

    /** Max backoff cap. */
    private static final long MAX_BACKOFF_MS = 60_000L;

    // ------------ Types ------------
    public static final class NodeInfo {
        public final String nodeId;

        // Metrics (optional; used for least-loaded selection if you ever need it)
        public volatile long freeBytes;
        public volatile int openJobs;

        // Health
        /** Last successful probe/heartbeat time. */
        public volatile long lastSeenMs;
        /** Consecutive failures since last success. */
        public volatile int failureCount;
        /** Until when we should not route traffic (exponential backoff). */
        public volatile long backoffUntilMs;
        /** Last state transition time (UP/DOWN). */
        public volatile long lastChangeMs;
        /** Cached status (informational). */
        public volatile Status status = Status.UNKNOWN;

        public NodeInfo(String id) {
            this.nodeId = id;
            long now = System.currentTimeMillis();
            this.lastSeenMs = 0L;        // unknown until first success
            this.lastChangeMs = now;
            this.backoffUntilMs = 0L;
            this.failureCount = 0;
        }
    }

    public enum Status { UP, DOWN, UNKNOWN }

    // ------------ Storage ------------
    private static final Map<String, NodeInfo> NODES = new ConcurrentHashMap<>();

    private NodeRegistry() {}

    // ------------ Health helpers ------------

    /** Mark a successful probe/heartbeat; clears failures and backoff, sets UP. */
    public static void markSuccess(String nodeId, long freeBytes, int openJobs) {
        if (nodeId == null || nodeId.isBlank()) return;
        NodeInfo ni = NODES.computeIfAbsent(nodeId, NodeInfo::new);
        long now = System.currentTimeMillis();
        ni.freeBytes = freeBytes;
        ni.openJobs = openJobs;
        ni.lastSeenMs = now;
        ni.failureCount = 0;
        ni.backoffUntilMs = 0L;
        if (ni.status != Status.UP) {
            ni.status = Status.UP;
            ni.lastChangeMs = now;
            System.out.println("[NODES] " + nodeId + " -> UP");
        }
    }

    /**
     * Record a failed probe/operation.
     * Increases failureCount and sets exponential backoff.
     */
    public static void markFailure(String nodeId, String reason) {
        if (nodeId == null || nodeId.isBlank()) return;
        NodeInfo ni = NODES.computeIfAbsent(nodeId, NodeInfo::new);
        long now = System.currentTimeMillis();
        ni.failureCount = Math.min(ni.failureCount + 1, 1000);
        long backoff = Math.min(BASE_BACKOFF_MS * (1L << Math.min(ni.failureCount - 1, 15)), MAX_BACKOFF_MS);
        ni.backoffUntilMs = now + backoff;
        if (ni.status != Status.DOWN) {
            ni.status = Status.DOWN;
            ni.lastChangeMs = now;
        }
        System.err.println("[NODES] " + nodeId + " failure#" + ni.failureCount +
                " backoff=" + backoff + "ms reason=" + (reason == null ? "-" : reason));
    }

    /** Hard mark a node DOWN (e.g., container removed). */
    public static void markDown(String nodeId, String reason) {
        if (nodeId == null || nodeId.isBlank()) return;
        NodeInfo ni = NODES.computeIfAbsent(nodeId, NodeInfo::new);
        long now = System.currentTimeMillis();
        ni.status = Status.DOWN;
        ni.backoffUntilMs = now + Math.min(BASE_BACKOFF_MS, MAX_BACKOFF_MS);
        ni.lastChangeMs = now;
        System.err.println("[NODES] " + nodeId + " -> DOWN " + (reason == null ? "" : ("(" + reason + ")")));
    }

    /** True if node is healthy now. */
    public static boolean isHealthy(String nodeId) {
        NodeInfo ni = NODES.get(nodeId);
        if (ni == null) return false;
        long now = System.currentTimeMillis();
        boolean fresh = (now - ni.lastSeenMs) < STALE_MS;
        boolean noBackoff = now >= ni.backoffUntilMs;
        return fresh && noBackoff;
    }

    /** Return current healthy node IDs (ordered as originally configured is up to caller). */
    public static List<String> healthyIds(List<String> configuredOrder) {
        List<String> out = new ArrayList<>();
        if (configuredOrder == null) return out;
        for (String id : configuredOrder) {
            if (isHealthy(id)) out.add(id);
        }
        return out;
    }

    // ------------ Legacy/metrics compatibility ------------

    /** Insert or update a node's metrics and treat as success/heartbeat. */
    public static void upsert(String nodeId, long freeBytes, int openJobs) {
        markSuccess(nodeId, freeBytes, openJobs);
    }

    /** Return a healthy node with the most free space, then fewest open jobs. */
    public static NodeInfo pickLeastLoaded() {
        final long now = System.currentTimeMillis();
        return NODES.values().stream()
                .filter(n -> (now - n.lastSeenMs) < STALE_MS && now >= n.backoffUntilMs)
                .sorted(Comparator
                        .comparingLong((NodeInfo n) -> -n.freeBytes)   // prefer more free space
                        .thenComparingInt(n -> n.openJobs))            // then fewer jobs
                .findFirst()
                .orElse(null);
    }

    // ------------ Accessors ------------

    public static NodeInfo get(String nodeId) {
        return NODES.get(nodeId);
    }

    public static int size() {
        return NODES.size();
    }
}
