import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Admin health endpoints:
 *
 *  GET /admin/health    -> JSON with node health states
 *  GET /admin/health/ui -> tiny HTML page with a Refresh button (green/red)
 *
 * Uses:
 *   - CHUNK_NODES: to decide which nodes to show and in what order
 *   - NodeRegistry: to read health/backoff/failures
 */
public final class HealthApi {

    private HealthApi() {}

    /** Register both endpoints on your existing HttpServer. */
    public static void register(HttpServer server) {
        server.createContext("/admin/health", new HealthHandler());
        server.createContext("/admin/health/ui", new HealthUiHandler());
        System.out.println("[LB] Registered /admin/health and /admin/health/ui");
    }

    // --------------------- JSON ---------------------

    private static final class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }

            String nodesCsv = getenvOrDefault("CHUNK_NODES", "");
            List<String> ids = parseCsv(nodesCsv);

            String json = toJson(ids);
            byte[] body = json.getBytes(StandardCharsets.UTF_8);

            ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        }
    }

    private static String toJson(List<String> ids) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"nodes\":[");
        boolean first = true;
        long now = System.currentTimeMillis();
        for (String id : ids) {
            NodeRegistry.NodeInfo ni = NodeRegistry.get(id);
            boolean healthy = NodeRegistry.isHealthy(id);
            if (!first) sb.append(',');
            first = false;
            sb.append("{")
              .append("\"id\":\"").append(escape(id)).append("\",")
              .append("\"status\":\"").append(ni == null ? "UNKNOWN" : ni.status).append("\",")
              .append("\"healthy\":").append(healthy).append(',')
              .append("\"lastSeenMs\":").append(ni == null ? 0 : ni.lastSeenMs).append(',')
              .append("\"ageMs\":").append(ni == null ? -1 : (now - ni.lastSeenMs)).append(',')
              .append("\"failureCount\":").append(ni == null ? 0 : ni.failureCount).append(',')
              .append("\"backoffUntilMs\":").append(ni == null ? 0 : ni.backoffUntilMs)
              .append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    // --------------------- Minimal UI ---------------------

    private static final class HealthUiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            byte[] body = UI_HTML.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        }
    }

    // NOTE: Keep REAL '<' '>' characters here (do not HTML-escape).
    private static final String UI_HTML = """
<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <title>Mini-Cloud • Storage Health</title>
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <style>
    :root { color-scheme: light dark; }
    body { font-family: system-ui,Segoe UI,Roboto,Arial,sans-serif; margin: 24px; }
    h1 { font-size: 1.25rem; margin: 0 0 12px; }
    .row { display: flex; align-items: center; gap: 8px; margin: 6px 0; }
    .badge { display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 0.9rem; }
    .up { background: #16a34a; color: #fff; }
    .down { background: #dc2626; color: #fff; }
    .unk { background: #6b7280; color: #fff; }
    button { padding: 6px 12px; font-size: 0.95rem; border-radius: 6px; border: 1px solid #888; cursor: pointer; }
    #stamp { color: #888; font-size: 0.85rem; margin-left: 8px; }
    .mono { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; }
    .grid { margin-top: 12px; }
  </style>
</head>
<body>
  <h1>Storage Health</h1>
  <div>
    <button id="refresh">Refresh</button><span id="stamp"></span>
  </div>
  <div class="grid" id="grid"></div>

  <script>
    async function load() {
      try {
        const res = await fetch('/admin/health', { cache: 'no-store' });
        const data = await res.json();
        const grid = document.getElementById('grid');
        grid.innerHTML = '';
        (data.nodes || []).forEach(n => {
          const healthy = !!n.healthy;
          let cls = 'unk', label = n.status || 'UNKNOWN';
          if (n.status === 'UP' && healthy) { cls = 'up'; label = 'UP'; }
          else if (n.status === 'DOWN' || !healthy) { cls = 'down'; label = 'DOWN'; }
          const age = (typeof n.ageMs === 'number' && n.ageMs >= 0) ? (Math.round(n.ageMs/100)/10)+'s' : 'n/a';
          const div = document.createElement('div');
          div.className = 'row';
          div.innerHTML =
            `<span class="mono">`+ n.id +`</span>` +
            ` <span class="badge `+cls+`">`+label+`</span>` +
            ` <span class="mono" title="last seen age">age=`+age+`</span>` +
            ` <span class="mono" title="failures/backoff">fail=`+(n.failureCount||0)+`</span>`;
          grid.appendChild(div);
        });
        document.getElementById('stamp').textContent = 'Updated ' + new Date().toLocaleTimeString();
      } catch (e) {
        document.getElementById('grid').innerHTML = '<div class="row"><span class="badge down">ERROR</span> failed to load /admin/health</div>';
      }
    }
    document.getElementById('refresh').addEventListener('click', load);
    load();
  </script>
</body>
</html>
""";

    // --------------------- utils ---------------------

    private static String getenvOrDefault(String key, String def) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? def : v;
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

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void sendText(HttpExchange ex, int code, String msg) throws IOException {
        byte[] body = msg.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }
}