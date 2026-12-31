import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * HealthCheckService
 * ------------------
 * Periodically probes storage containers and updates NodeRegistry health.
 *
 * Probe method:
 *   - TCP connect to SSH port and read the initial banner ("SSH-...").
 *   - This is fast, keyless, and proves the container's sshd is alive.
 *   - If the banner is received, we mark node UP; otherwise we mark failure (DOWN with backoff).
 *
 * Node ↔ host:port mapping (index-aligned):
 *   CHUNK_NODES        = "c2,c3"
 *   SFTP_SCAN_TARGETS  = "file-storage-1:22,file-storage-2:22"
 *   (also supports SFTP_TARGETS for compatibility)
 *   -> c2 -> file-storage-1:22, c3 -> file-storage-2:22
 *
 * Env:
 *   HEALTHCHECK_INTERVAL_MS  (default 5000)
 *   HEALTHCHECK_TIMEOUT_MS   (default 2000)
 *   CHUNK_NODES              (required to enable)
 *   SFTP_SCAN_TARGETS or SFTP_TARGETS
 */
public final class HealthCheckService implements Runnable {

    private static final String ENV_NODES         = "CHUNK_NODES";
    private static final String ENV_TARGETS_A     = "SFTP_SCAN_TARGETS"; // your compose already sets this
    private static final String ENV_TARGETS_B     = "SFTP_TARGETS";      // also accepted
    private static final String ENV_INTERVAL_MS   = "HEALTHCHECK_INTERVAL_MS";
    private static final String ENV_TIMEOUT_MS    = "HEALTHCHECK_TIMEOUT_MS";

    private static final long DEFAULT_INTERVAL_MS = 5_000L;
    private static final int  DEFAULT_TIMEOUT_MS  = 2_000;

    private final List<Target> targets;
    private final long intervalMs;
    private final int timeoutMs;

    private volatile boolean running = false;
    private Thread thread;

    private static final class Target {
        final String nodeId;
        final String host;
        final int port;
        Target(String nodeId, String host, int port) {
            this.nodeId = nodeId;
            this.host = host;
            this.port = port;
        }
        @Override public String toString() { return nodeId + "@" + host + ":" + port; }
    }

    // -------------------------- Public API --------------------------

    /** Create with env-configured nodes/targets. Service is disabled if config incomplete. */
    public static HealthCheckService createFromEnv() {
        List<String> nodeIds = parseCsv(System.getenv(ENV_NODES));
        List<HostPort> hp = parseTargets(getTargetsEnv());
        if (nodeIds.isEmpty() || hp.isEmpty()) {
            System.err.println("[HEALTH] Disabled: CHUNK_NODES or SFTP_* TARGETS missing/empty.");
            return new HealthCheckService(Collections.emptyList(),
                    getenvLong(ENV_INTERVAL_MS, DEFAULT_INTERVAL_MS),
                    getenvInt(ENV_TIMEOUT_MS, DEFAULT_TIMEOUT_MS));
        }
        int n = Math.min(nodeIds.size(), hp.size());
        if (nodeIds.size() != hp.size()) {
            System.err.println("[HEALTH] WARNING: CHUNK_NODES count != TARGETS count ("
                    + nodeIds.size() + " vs " + hp.size() + "). Using first " + n + " pairs.");
        }
        List<Target> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            HostPort t = hp.get(i);
            list.add(new Target(nodeIds.get(i), t.host, t.port));
        }
        long interval = getenvLong(ENV_INTERVAL_MS, DEFAULT_INTERVAL_MS);
        int timeout = getenvInt(ENV_TIMEOUT_MS, DEFAULT_TIMEOUT_MS);
        return new HealthCheckService(list, interval, timeout);
    }

    /** Start background thread (no-op if already started). */
    public synchronized void start() {
        if (targets.isEmpty()) {
            System.err.println("[HEALTH] Not started (no targets configured).");
            return;
        }
        if (running) return;
        running = true;
        thread = new Thread(this, "StorageHealthChecker");
        thread.setDaemon(true);
        thread.start();
        System.out.println("[HEALTH] Started. intervalMs=" + intervalMs + " timeoutMs=" + timeoutMs
                + " targets=" + targets);
    }

    /** Stop background thread gracefully. */
    public synchronized void stop() {
        running = false;
        if (thread != null) {
            try { thread.interrupt(); } catch (Exception ignore) {}
        }
    }

    // -------------------------- Internals --------------------------

    private HealthCheckService(List<Target> targets, long intervalMs, int timeoutMs) {
        this.targets = targets;
        this.intervalMs = intervalMs;
        this.timeoutMs = timeoutMs;
    }

    @Override
    public void run() {
        while (running) {
            long started = System.currentTimeMillis();
            try {
                for (Target t : targets) {
                    probeOne(t);
                }
            } catch (Throwable e) {
                System.err.println("[HEALTH] Loop error: " + e.getMessage());
            }
            long spent = System.currentTimeMillis() - started;
            long sleep = Math.max(250L, intervalMs - spent);
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException ie) {
                // allow exit
            }
        }
        System.out.println("[HEALTH] Stopped.");
    }

    private void probeOne(Target t) {
        boolean ok = false;
        String reason = null;
        try {
            ok = pingSshBanner(t.host, t.port, timeoutMs);
        } catch (Exception e) {
            reason = e.getClass().getSimpleName() + ":" + e.getMessage();
        }

        if (ok) {
            // We don’t know free space or open jobs here → set to 0.
            NodeRegistry.markSuccess(t.nodeId, 0L, 0);
            // Optional: throttle logs on steady UP; we only log state transitions in NodeRegistry.
        } else {
            if (reason == null) reason = "no-banner-or-timeout";
            NodeRegistry.markFailure(t.nodeId, reason);
        }
    }

    /**
     * Minimal SSH health probe:
     *  - Connect to host:port with timeout.
     *  - Read a small banner; SSH servers send "SSH-2.0-..." immediately upon connect.
     *  - Return true if the banner begins with "SSH-".
     */
    private static boolean pingSshBanner(String host, int port, int timeoutMs) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            InputStream in = s.getInputStream();
            byte[] buf = new byte[64];
            int r = in.read(buf);
            if (r <= 0) return false;
            String banner = new String(buf, 0, r, StandardCharsets.US_ASCII).trim();
            return banner.startsWith("SSH-");
        }
    }

    // -------------------------- Parsing helpers --------------------------

    private static String getTargetsEnv() {
        String a = System.getenv(ENV_TARGETS_A);
        if (a != null && !a.isBlank()) return a;
        String b = System.getenv(ENV_TARGETS_B);
        return (b == null) ? "" : b;
    }

    private static List<String> parseCsv(String csv) {
        if (csv == null || csv.isBlank()) return Collections.emptyList();
        String[] parts = csv.split(",");
        List<String> list = new ArrayList<>(parts.length);
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) list.add(t);
        }
        return list;
    }

    private static final class HostPort {
        final String host; final int port;
        HostPort(String h, int p){ host = h; port = p; }
    }
    private static List<HostPort> parseTargets(String csv) {
        if (csv == null || csv.isBlank()) return Collections.emptyList();
        List<HostPort> list = new ArrayList<>();
        for (String part : csv.split(",")) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            String[] hp = t.split(":");
            String h = hp[0].trim();
            int p = (hp.length > 1 ? safeInt(hp[1].trim(), 22) : 22);
            list.add(new HostPort(h, p));
        }
        return list;
    }
    private static int safeInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    private static long getenvLong(String k, long def) {
        String v = System.getenv(k);
        if (v == null || v.isBlank()) return def;
        try { return Long.parseLong(v.trim()); } catch (Exception e) { return def; }
    }
    private static int getenvInt(String k, int def) {
        String v = System.getenv(k);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v.trim()); } catch (Exception e) { return def; }
    }
}
