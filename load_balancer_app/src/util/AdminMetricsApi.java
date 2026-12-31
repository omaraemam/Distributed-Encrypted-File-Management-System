import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.*;

/**
 * AdminMetricsApi
 *
 * Endpoint: GET /api/metrics
 *
 * Formats:
 *   - JSON (default):            /api/metrics
 *   - Human-readable text:       /api/metrics?format=text
 *   - Simple HTML (explained):   /api/metrics?format=html
 *
 * Security (optional):
 *   If env METRICS_SECRET is set, require header: X-Metrics-Secret: <value>
 *
 * Wire-up in MainServer:
 *   server.createContext("/api/metrics", AdminMetricsApi.handler());
 */
public final class AdminMetricsApi {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private AdminMetricsApi() {}

    public static HttpHandler handler() {
        return exchange -> {
            try {
                if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendText(exchange, HttpURLConnection.HTTP_BAD_METHOD, "Only GET allowed");
                    return;
                }

                // Optional shared-secret
                String required = getenvTrim("METRICS_SECRET", null);
                if (required != null && !required.isBlank()) {
                    String got = headerFirst(exchange.getRequestHeaders(), "X-Metrics-Secret");
                    if (got == null || !got.equals(required)) {
                        sendText(exchange, HttpURLConnection.HTTP_UNAUTHORIZED, "Unauthorized");
                        return;
                    }
                }

                String fmt = getQueryParam(exchange, "format");
                Map<String, Object> snapshot = buildSnapshot();

                if ("text".equalsIgnoreCase(fmt)) {
                    sendText(exchange, HttpURLConnection.HTTP_OK, toExplainedText(snapshot));
                    return;
                }
                if ("html".equalsIgnoreCase(fmt)) {
                    sendHtml(exchange, HttpURLConnection.HTTP_OK, toExplainedHtml(snapshot));
                    return;
                }

                // Default JSON
                sendJson(exchange, HttpURLConnection.HTTP_OK, GSON.toJson(snapshot));

            } catch (Exception e) {
                e.printStackTrace();
                sendText(exchange, HttpURLConnection.HTTP_INTERNAL_ERROR, "metrics error: " + e.getMessage());
            }
        };
    }

    // -----------------------------------------------------------
    // Build the canonical metrics map (same as JSON structure)
    // -----------------------------------------------------------
    private static Map<String, Object> buildSnapshot() {
        Map<String, Object> root = new LinkedHashMap<>();

        // ---------- time / uptime ----------
        long uptimeMs = ManagementFactory.getRuntimeMXBean().getUptime();
        root.put("timeIso", Instant.now().toString());
        root.put("uptimeSec", uptimeMs / 1000);

        // ---------- JVM ----------
        Map<String, Object> jvm = new LinkedHashMap<>();
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        MemoryUsage non  = mem.getNonHeapMemoryUsage();
        ThreadMXBean tm  = ManagementFactory.getThreadMXBean();

        jvm.put("heapUsedMB",      toMB(heap.getUsed()));
        jvm.put("heapCommittedMB", toMB(heap.getCommitted()));
        jvm.put("heapMaxMB",       toMB(heap.getMax()));
        jvm.put("nonHeapUsedMB",   toMB(non.getUsed()));
        jvm.put("threadCount",     tm.getThreadCount());
        root.put("jvm", jvm);

        // ---------- Router ----------
        Map<String, Object> router = new LinkedHashMap<>();
        boolean routerEnabled = PartitionRouter.chunkRoutingEnabled();
        router.put("enabled", routerEnabled);
        try {
            List<String> healthy = PartitionRouter.healthyNodeIds();
            router.put("healthyNodes", healthy);
        } catch (Throwable ignore) {
            router.put("healthyNodes", List.of());
        }
        root.put("router", router);

        // ---------- Locks ----------
        Map<String, Object> locks = new LinkedHashMap<>();
        try {
            locks.put("tracked", LockManager.trackedLocks());
        } catch (Throwable ignore) {
            locks.put("tracked", 0);
        }
        root.put("locks", locks);

        // ---------- Topics / MQTT ----------
        Map<String, Object> topics = new LinkedHashMap<>();
        topics.put("read",   MqttConfig.LB_FILES_READ);
        topics.put("write",  MqttConfig.LB_FILES_WRITE);
        topics.put("export", MqttConfig.LB_FILES_EXPORT);
        topics.put("delete", MqttConfig.LB_FILES_DELETE);
        topics.put("create", MqttConfig.LB_FILES_CREATE);
        root.put("topics", topics);

        Map<String, Object> mqtt = new LinkedHashMap<>();
        mqtt.put("brokerHost", MqttConfig.BROKER_HOST);
        mqtt.put("brokerPort", MqttConfig.BROKER_PORT);
        root.put("mqtt", mqtt);

        // ---------- DB usage ----------
        Map<String, Object> db = collectDbUsage();
        root.put("db", db);

        // ---------- Storage health via NodeRegistry + CHUNK_NODES ----------
        Map<String, Object> storage = new LinkedHashMap<>();
        storage.put("nodes", collectStorageHealthFromRegistry());
        // merge per-node usage if present in db.chunks.byNode
        Object chunks = db.get("chunks");
        if (chunks instanceof Map) {
            Object byNode = ((Map<?, ?>) chunks).get("byNode");
            if (byNode instanceof Map) {
                storage.put("usageByNode", byNode);
            }
        }
        root.put("storage", storage);

        // ---------- Env / build ----------
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("CHUNK_NODES",        getenvTrim("CHUNK_NODES", ""));
        env.put("CHUNK_SCAN_TARGETS", getenvTrim("CHUNK_SCAN_TARGETS", ""));
        env.put("SFTP_BASE_DIR",      getenvTrim("SFTP_BASE_DIR", ""));
        env.put("SFTP_USER",          getenvTrim("SFTP_USER", ""));
        env.put("ROUTER_STALE_MS",    getenvTrim("ROUTER_STALE_MS", "30000"));
        root.put("env", env);

        Map<String, Object> build = new LinkedHashMap<>();
        build.put("version",   getenvTrim("LB_VERSION", "dev"));
        build.put("buildTime", getenvTrim("LB_BUILD_TIME", "n/a"));
        root.put("build", build);

        return root;
    }

    // -----------------------------------------------------------
    // Human-readable TEXT with explanations
    // -----------------------------------------------------------
    private static String toExplainedText(Map<String, Object> s) {
        StringBuilder sb = new StringBuilder(2048);

        // Uptime / time
        sb.append("LOAD BALANCER METRICS\n");
        sb.append("──────────────────────\n");
        sb.append("Time (UTC): ").append(s.get("timeIso")).append('\n');
        sb.append("Uptime:     ").append(s.get("uptimeSec")).append(" sec\n\n");

        // JVM
        Map<?,?> jvm = asMap(s.get("jvm"));
        if (jvm != null) {
            sb.append("JVM (Java process health)\n");
            sb.append("- Heap Used:      ").append(jvm.get("heapUsedMB")).append(" MB (current memory being used by the app)\n");
            sb.append("- Heap Committed: ").append(jvm.get("heapCommittedMB")).append(" MB (reserved from OS)\n");
            sb.append("- Heap Max:       ").append(jvm.get("heapMaxMB")).append(" MB (upper bound)\n");
            sb.append("- Non-Heap Used:  ").append(jvm.get("nonHeapUsedMB")).append(" MB (class metadata, JIT, etc.)\n");
            sb.append("- Thread Count:   ").append(jvm.get("threadCount")).append(" (active threads)\n\n");
        }

        // Router
        Map<?,?> router = asMap(s.get("router"));
        if (router != null) {
            sb.append("Router (chunk scheduling)\n");
            sb.append("- Enabled: ").append(router.get("enabled")).append("\n");
            sb.append("- Healthy Nodes: ").append(router.get("healthyNodes")).append("\n\n");
        }

        // Locks
        Map<?,?> locks = asMap(s.get("locks"));
        if (locks != null) {
            sb.append("Operation Locks\n");
            sb.append("- Tracked Locks: ").append(locks.get("tracked"))
              .append(" (number of file IDs currently in the in-memory lock map; \n")
              .append("  protects against concurrent READ/WRITE/EXPORT/DELETE on the same file).\n\n");
        }

        // MQTT / Topics
        Map<?,?> mqtt = asMap(s.get("mqtt"));
        Map<?,?> topics = asMap(s.get("topics"));
        if (mqtt != null) {
            sb.append("MQTT / Topics\n");
            sb.append("- Broker: ").append(mqtt.get("brokerHost")).append(':').append(mqtt.get("brokerPort")).append('\n');
        }
        if (topics != null) {
            sb.append("- LB→FP topics: ").append(topics).append('\n');
        }
        sb.append('\n');

        // DB usage
        Map<?,?> db = asMap(s.get("db"));
        if (db != null) {
            Map<?,?> files = asMap(db.get("files"));
            Map<?,?> chunks = asMap(db.get("chunks"));

            sb.append("Database Usage (MySQL)\n");
            if (files != null) {
                sb.append("- Files:  count=").append(files.get("count"))
                  .append(", totalBytes=").append(files.get("totalBytes"))
                  .append(" (total size of final small files)\n");
            }
            if (chunks != null) {
                sb.append("- Chunks: count=").append(chunks.get("count"))
                  .append(", totalBytes=").append(chunks.get("totalBytes"))
                  .append(", available=").append(chunks.get("available"))
                  .append(" (distributed parts for large files)\n");
                Map<?,?> byNode = asMap(chunks.get("byNode"));
                if (byNode != null && !byNode.isEmpty()) {
                    sb.append("  Per-node chunk distribution (helps detect imbalance):\n");
                    for (Map.Entry<?,?> e : byNode.entrySet()) {
                        Map<?,?> row = asMap(e.getValue());
                        sb.append("    • ").append(e.getKey()).append(": count=").append(row.get("count"));
                        if (row.containsKey("bytes")) sb.append(", bytes=").append(row.get("bytes"));
                        sb.append('\n');
                    }
                }
            }
            sb.append('\n');
        }

        // Storage
        Map<?,?> storage = asMap(s.get("storage"));
        if (storage != null) {
            sb.append("Storage Containers (via NodeRegistry)\n");
            List<?> nodes = asList(storage.get("nodes"));
            if (nodes == null || nodes.isEmpty()) {
                sb.append("- No nodes reported. Check CHUNK_NODES env.\n");
            } else {
                for (Object obj : nodes) {
                    Map<?,?> n = asMap(obj);
                    String id = String.valueOf(n.get("id"));
                    String status = String.valueOf(n.get("status"));
                    Object ageMs = n.get("ageMs");
                    sb.append("  • ").append(id).append(": ").append(status)
                      .append(" (time since last heartbeat ≈ ").append(ageMs).append(" ms)\n");
                }
            }
            Map<?,?> usageByNode = asMap(storage.get("usageByNode"));
            if (usageByNode != null && !usageByNode.isEmpty()) {
                sb.append("  Usage by node (from DB):\n");
                for (Map.Entry<?,?> e : usageByNode.entrySet()) {
                    Map<?,?> row = asMap(e.getValue());
                    sb.append("    • ").append(e.getKey()).append(": count=").append(row.get("count"));
                    if (row.containsKey("bytes")) sb.append(", bytes=").append(row.get("bytes"));
                    sb.append('\n');
                }
            }
            sb.append('\n');
        }

        // Env / build
        Map<?,?> env = asMap(s.get("env"));
        Map<?,?> build = asMap(s.get("build"));
        if (env != null) {
            sb.append("Environment (selected)\n");
            for (Map.Entry<?,?> e : env.entrySet()) {
                sb.append("- ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            }
            sb.append('\n');
        }
        if (build != null) {
            sb.append("Build\n");
            sb.append("- Version: ").append(build.get("version")).append('\n');
            sb.append("- Time:    ").append(build.get("buildTime")).append('\n');
        }

        return sb.toString();
    }

    // -----------------------------------------------------------
    // Simple HTML with explanations (no external assets)
    // -----------------------------------------------------------
    private static String toExplainedHtml(Map<String, Object> s) {
        String escTime = esc(String.valueOf(s.get("timeIso")));
        String escUptime = esc(String.valueOf(s.get("uptimeSec")));
        Map<?,?> jvm = asMap(s.get("jvm"));
        Map<?,?> router = asMap(s.get("router"));
        Map<?,?> locks = asMap(s.get("locks"));
        Map<?,?> mqtt = asMap(s.get("mqtt"));
        Map<?,?> topics = asMap(s.get("topics"));
        Map<?,?> db = asMap(s.get("db"));
        Map<?,?> storage = asMap(s.get("storage"));
        Map<?,?> env = asMap(s.get("env"));
        Map<?,?> build = asMap(s.get("build"));

        StringBuilder b = new StringBuilder(4096);
        b.append("<!doctype html><html><head><meta charset='utf-8'>")
         .append("<title>Load Balancer Metrics</title>")
         .append("<style>body{font-family:Segoe UI,Arial,sans-serif;margin:16px;}h1,h2{margin:8px 0}code,pre{background:#f6f8fa;padding:2px 4px;border-radius:4px}section{margin-bottom:16px}table{border-collapse:collapse}td,th{border:1px solid #ddd;padding:4px 8px}</style>")
         .append("</head><body>");

        b.append("<h1>Load Balancer Metrics</h1>")
         .append("<p><strong>Time (UTC):</strong> ").append(escTime)
         .append("<br><strong>Uptime:</strong> ").append(escUptime).append(" sec</p>");

        // JVM
        if (jvm != null) {
            b.append("<section><h2>JVM (Java process health)</h2><ul>");
            li(b, "Heap Used", mb(jvm.get("heapUsedMB")) + " MB — memory currently used by the app");
            li(b, "Heap Committed", mb(jvm.get("heapCommittedMB")) + " MB — memory reserved from OS");
            li(b, "Heap Max", mb(jvm.get("heapMaxMB")) + " MB — upper bound");
            li(b, "Non-Heap Used", mb(jvm.get("nonHeapUsedMB")) + " MB — class metadata, JIT, etc.");
            li(b, "Thread Count", String.valueOf(jvm.get("threadCount")));
            b.append("</ul></section>");
        }

        // Router
        if (router != null) {
            b.append("<section><h2>Router (chunk scheduling)</h2><ul>");
            li(b, "Enabled", String.valueOf(router.get("enabled")));
            li(b, "Healthy Nodes", String.valueOf(router.get("healthyNodes")));
            b.append("</ul><p><small>The router decides which storage container handles each chunk (hash/round-robin). A node is healthy if its last heartbeat is recent.</small></p></section>");
        }

        // Locks
        if (locks != null) {
            b.append("<section><h2>Operation Locks</h2><ul>");
            li(b, "Tracked Locks", String.valueOf(locks.get("tracked")));
            b.append("</ul><p><small>Short-lived, per-file in-memory locks that prevent concurrent READ/WRITE/EXPORT/DELETE on the same file.</small></p></section>");
        }

        // MQTT/Topics
        if (mqtt != null || topics != null) {
            b.append("<section><h2>MQTT & Topics</h2><ul>");
            if (mqtt != null) {
                li(b, "Broker", esc(mqtt.get("brokerHost")) + ":" + esc(mqtt.get("brokerPort")));
            }
            if (topics != null) {
                li(b, "LB→FP Topics", esc(topics.toString()));
            }
            b.append("</ul></section>");
        }

        // DB usage
        if (db != null) {
            Map<?,?> files = asMap(db.get("files"));
            Map<?,?> chunks = asMap(db.get("chunks"));
            b.append("<section><h2>Database Usage (MySQL)</h2><ul>");
            if (files != null) {
                li(b, "Files", "count=" + esc(files.get("count")) + ", totalBytes=" + esc(files.get("totalBytes")) + " — final small files stored per file owner/fileId");
            }
            if (chunks != null) {
                li(b, "Chunks", "count=" + esc(chunks.get("count")) + ", totalBytes=" + esc(chunks.get("totalBytes")) + ", available=" + esc(chunks.get("available")) + " — distributed parts for large files");
                Map<?,?> byNode = asMap(chunks.get("byNode"));
                if (byNode != null && !byNode.isEmpty()) {
                    b.append("<p><strong>Per-node chunk distribution:</strong></p><table><tr><th>Node</th><th>Count</th><th>Bytes</th></tr>");
                    for (Map.Entry<?,?> e : byNode.entrySet()) {
                        Map<?,?> row = asMap(e.getValue());
                        b.append("<tr><td>").append(esc(e.getKey())).append("</td><td>")
                         .append(esc(row.get("count"))).append("</td><td>")
                         .append(esc(row.get("bytes"))).append("</td></tr>");
                    }
                    b.append("</table>");
                }
            }
            b.append("</ul></section>");
        }

        // Storage (health + usageByNode)
        if (storage != null) {
            b.append("<section><h2>Storage Containers</h2>");
            List<?> nodes = asList(storage.get("nodes"));
            if (nodes == null || nodes.isEmpty()) {
                b.append("<p>No nodes reported. Check CHUNK_NODES env.</p>");
            } else {
                b.append("<table><tr><th>Node</th><th>Status</th><th>Age (ms)</th></tr>");
                for (Object obj : nodes) {
                    Map<?,?> n = asMap(obj);
                    b.append("<tr><td>").append(esc(n.get("id"))).append("</td><td>")
                     .append(esc(n.get("status"))).append("</td><td>")
                     .append(esc(n.get("ageMs"))).append("</td></tr>");
                }
                b.append("</table><p><small>Status is UP if the most recent heartbeat is within ROUTER_STALE_MS.</small></p>");
            }
            Map<?,?> usageByNode = asMap(storage.get("usageByNode"));
            if (usageByNode != null && !usageByNode.isEmpty()) {
                b.append("<h3>Usage by Node (from DB)</h3><table><tr><th>Node</th><th>Count</th><th>Bytes</th></tr>");
                for (Map.Entry<?,?> e : usageByNode.entrySet()) {
                    Map<?,?> row = asMap(e.getValue());
                    b.append("<tr><td>").append(esc(e.getKey())).append("</td><td>")
                     .append(esc(row.get("count"))).append("</td><td>")
                     .append(esc(row.get("bytes"))).append("</td></tr>");
                }
                b.append("</table>");
            }
            b.append("</section>");
        }

        // Env / Build
        if (env != null) {
            b.append("<section><h2>Environment</h2><ul>");
            for (Map.Entry<?,?> e : env.entrySet()) li(b, String.valueOf(e.getKey()), esc(e.getValue()));
            b.append("</ul></section>");
        }
        if (build != null) {
            b.append("<section><h2>Build</h2><ul>");
            li(b, "Version", esc(build.get("version")));
            li(b, "Build Time", esc(build.get("buildTime")));
            b.append("</ul></section>");
        }

        b.append("</body></html>");
        return b.toString();
    }

    // -----------------------------------------------------------
    // Storage health via NodeRegistry + CHUNK_NODES
    // -----------------------------------------------------------
    private static List<Map<String, Object>> collectStorageHealthFromRegistry() {
        List<Map<String, Object>> out = new ArrayList<>();
        String nodesCsv = getenvTrim("CHUNK_NODES", "");
        List<String> ids = parseCsv(nodesCsv);
        if (ids.isEmpty()) return out;

        long now = System.currentTimeMillis();
        long staleMs = getenvLong("ROUTER_STALE_MS", 30_000L);

        for (String id : ids) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            try {
                NodeRegistry.NodeInfo ni = NodeRegistry.get(id);
                if (ni != null) {
                    long age = now - ni.lastSeenMs;
                    boolean healthy = age >= 0 && age < staleMs;
                    row.put("status", healthy ? "UP" : "DOWN");
                    row.put("healthy", healthy);
                    row.put("lastSeenMs", ni.lastSeenMs);
                    row.put("ageMs", Math.max(0, age));
                } else {
                    row.put("status", "UNKNOWN");
                    row.put("healthy", false);
                    row.put("lastSeenMs", null);
                    row.put("ageMs", null);
                }
            } catch (Throwable t) {
                row.put("status", "UNKNOWN");
                row.put("healthy", false);
            }
            out.add(row);
        }
        return out;
    }

    // -----------------------------------------------------------
    // DB usage stats (files + chunks)
    // -----------------------------------------------------------
    private static Map<String, Object> collectDbUsage() {
        Map<String, Object> db = new LinkedHashMap<>();
        Map<String, Object> files = new LinkedHashMap<>();
        Map<String, Object> chunks = new LinkedHashMap<>();

        long fileCount = 0L;
        long fileBytes = 0L;

        try (Connection c = Db.getConnection();
             PreparedStatement ps1 = c.prepareStatement("SELECT COUNT(*) FROM files");
             PreparedStatement ps2 = c.prepareStatement("SELECT COALESCE(SUM(size_bytes),0) FROM files");
             ResultSet r1 = ps1.executeQuery();
             ResultSet r2 = ps2.executeQuery()) {

            if (r1.next()) fileCount = r1.getLong(1);
            if (r2.next()) fileBytes = r2.getLong(1);
        } catch (Exception e) {
            // tolerate absence
        }
        files.put("count", fileCount);
        files.put("totalBytes", fileBytes);
        db.put("files", files);

        // ---- chunks: best-effort; tolerate missing table/columns ----
        boolean chunksAvailable = false;
        long chunkCount = 0L;
        long chunkBytes = 0L;
        Map<String, Object> byNode = new LinkedHashMap<>();

        // Try partition_id with size_bytes
        if (!chunksAvailable) {
            try (Connection c = Db.getConnection();
                 PreparedStatement psAll = c.prepareStatement(
                         "SELECT COUNT(*) AS c, COALESCE(SUM(size_bytes),0) AS b FROM file_chunks");
                 PreparedStatement psNode = c.prepareStatement(
                         "SELECT partition_id, COUNT(*) AS c, COALESCE(SUM(size_bytes),0) AS b FROM file_chunks GROUP BY partition_id");
                 ResultSet rsAll = psAll.executeQuery()) {

                if (rsAll.next()) {
                    chunkCount = rsAll.getLong("c");
                    chunkBytes = rsAll.getLong("b");
                }
                try (ResultSet rsNode = psNode.executeQuery()) {
                    while (rsNode.next()) {
                        String node = rsNode.getString("partition_id");
                        long ccount = rsNode.getLong("c");
                        long cbytes = rsNode.getLong("b");
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("count", ccount);
                        row.put("bytes", cbytes);
                        byNode.put(node == null ? "(null)" : node, row);
                    }
                }
                chunksAvailable = true;
            } catch (Exception ignore) { /* fall through */ }
        }

        // Try node_id with size_bytes
        if (!chunksAvailable) {
            try (Connection c = Db.getConnection();
                 PreparedStatement psAll = c.prepareStatement(
                         "SELECT COUNT(*) AS c, COALESCE(SUM(size_bytes),0) AS b FROM file_chunks");
                 PreparedStatement psNode = c.prepareStatement(
                         "SELECT node_id, COUNT(*) AS c, COALESCE(SUM(size_bytes),0) AS b FROM file_chunks GROUP BY node_id");
                 ResultSet rsAll = psAll.executeQuery()) {

                if (rsAll.next()) {
                    chunkCount = rsAll.getLong("c");
                    chunkBytes = rsAll.getLong("b");
                }
                try (ResultSet rsNode = psNode.executeQuery()) {
                    while (rsNode.next()) {
                        String node = rsNode.getString("node_id");
                        long ccount = rsNode.getLong("c");
                        long cbytes = rsNode.getLong("b");
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("count", ccount);
                        row.put("bytes", cbytes);
                        byNode.put(node == null ? "(null)" : node, row);
                    }
                }
                chunksAvailable = true;
            } catch (Exception ignore) { /* fall through */ }
        }

        // Counts only (no sizes)
        if (!chunksAvailable) {
            try (Connection c = Db.getConnection();
                 PreparedStatement psAll = c.prepareStatement(
                         "SELECT COUNT(*) AS c FROM file_chunks");
                 PreparedStatement psNode = c.prepareStatement(
                         "SELECT COALESCE(partition_id, node_id) AS n, COUNT(*) AS c FROM file_chunks GROUP BY COALESCE(partition_id, node_id)");
                 ResultSet rsAll = psAll.executeQuery()) {

                if (rsAll.next()) {
                    chunkCount = rsAll.getLong("c");
                    chunkBytes = -1L; // unknown
                }
                try (ResultSet rsNode = psNode.executeQuery()) {
                    while (rsNode.next()) {
                        String node = rsNode.getString("n");
                        long ccount = rsNode.getLong("c");
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("count", ccount);
                        byNode.put(node == null ? "(null)" : node, row);
                    }
                }
                chunksAvailable = true;
            } catch (Exception ignore) { /* fall through */ }
        }

        chunks.put("available", chunksAvailable);
        chunks.put("count", chunkCount);
        chunks.put("totalBytes", chunkBytes);
        chunks.put("byNode", byNode);
        db.put("chunks", chunks);

        return db;
    }

    // -----------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------
    private static String getenvTrim(String key, String def) {
        try {
            String v = System.getenv(key);
            if (v == null) return def;
            v = v.trim();
            return v.isEmpty() ? def : v;
        } catch (Throwable t) {
            return def;
        }
    }

    private static long getenvLong(String k, long def) {
        String v = System.getenv(k);
        if (v == null || v.isBlank()) return def;
        try { return Long.parseLong(v.trim()); } catch (Exception e) { return def; }
    }

    private static List<String> parseCsv(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        String[] parts = csv.split(",");
        List<String> list = new ArrayList<>(parts.length);
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) list.add(t);
        }
        return list;
    }

    private static long toMB(long bytes) {
        if (bytes < 0) return -1;
        return bytes / (1024L * 1024L);
    }

    private static String headerFirst(Headers h, String name) {
        if (h == null || name == null) return null;
        List<String> vals = h.get(name);
        if (vals == null || vals.isEmpty()) return null;
        String v = vals.get(0);
        return (v == null) ? null : v.trim();
    }

    private static String getQueryParam(HttpExchange ex, String key) {
        try {
            String q = ex.getRequestURI().getRawQuery();
            if (q == null || q.isBlank()) return null;
            for (String part : q.split("&")) {
                int eq = part.indexOf('=');
                String k = (eq >= 0 ? part.substring(0, eq) : part).trim();
                String v = (eq >= 0 ? part.substring(eq + 1) : "").trim();
                if (k.equalsIgnoreCase(key)) return java.net.URLDecoder.decode(v, StandardCharsets.UTF_8);
            }
            return null;
        } catch (Exception ignore) {
            return null;
        }
    }

    private static void sendText(HttpExchange ex, int status, String body) {
        try {
            byte[] data = (body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8));
            Headers resp = ex.getResponseHeaders();
            resp.set("Content-Type", "text/plain; charset=utf-8");
            ex.sendResponseHeaders(status, data.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(data);
            }
        } catch (Exception ignore) { }
    }

    private static void sendHtml(HttpExchange ex, int status, String html) {
        try {
            byte[] data = (html == null ? new byte[0] : html.getBytes(StandardCharsets.UTF_8));
            Headers resp = ex.getResponseHeaders();
            resp.set("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(status, data.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(data);
            }
        } catch (Exception ignore) { }
    }

    private static void sendJson(HttpExchange ex, int status, String json) {
        try {
            byte[] data = (json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8));
            Headers resp = ex.getResponseHeaders();
            resp.set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(status, data.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(data);
            }
        } catch (Exception ignore) { }
    }

    // small render helpers
    private static Map<?,?> asMap(Object o) { return (o instanceof Map) ? (Map<?,?>) o : null; }
    private static List<?> asList(Object o) { return (o instanceof List) ? (List<?>) o : null; }
    private static String esc(Object o) { return (o == null) ? "" : String.valueOf(o).replace("<","&lt;").replace(">","&gt;"); }
    private static String mb(Object o) { return (o == null) ? "n/a" : String.valueOf(o); }
    private static void li(StringBuilder b, String k, String v) {
        b.append("<li><strong>").append(esc(k)).append(":</strong> ").append(esc(v)).append("</li>");
    }
}