import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Admin-only logs endpoint that maps DB columns to the JSON shape
 * expected by AuditLogController in the GUI.
 *
 * DB table (singular):
 *   audit_log(
 *     id BIGINT PK,
 *     ts TIMESTAMP,
 *     actor_user_id BIGINT,
 *     actor_email VARCHAR(255),
 *     action VARCHAR(128),
 *     target_user_id BIGINT NULL,
 *     target_email VARCHAR(255) NULL,
 *     success TINYINT(1),
 *     ip VARCHAR(64),
 *     details TEXT
 *   )
 *
 * JSON returned to GUI (field names expected by AuditLogController):
 *   id, ts (ISO-8601 Z), actorUserId, actorEmail, action,
 *   targetUserId, targetEmail, success, ip, details
 */
public final class AdminLogsApi {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_INSTANT;
    private static final String PATH = "/admin/logs";

    private AdminLogsApi() {}

    /** Mount /admin/logs (idempotent) */
    public static void register(HttpServer http) {
        try { http.removeContext(PATH); } catch (Exception ignore) {}
        http.createContext(PATH, AdminLogsApi::handle);
        System.out.println("[HTTP] Mounted " + PATH);
    }

    private static void handle(HttpExchange ex) {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "GET");
                send(ex, 405, "{\"error\":\"method not allowed\"}");
                return;
            }

            Long actorId = requireUid(ex); // throws if invalid token
            String role = safe(UserDao.findRoleById(actorId));
            role = role.isBlank() ? "user" : role.toLowerCase();
            if (!"admin".equals(role)) {
                send(ex, 403, "{\"error\":\"forbidden\"}");
                return;
            }

            int limit = 200;
            String q = ex.getRequestURI().getQuery();
            if (q != null) {
                // NOTE: real '&' here (not &amp;), we're parsing the actual query string
                for (String p : q.split("&")) {
                    String[] kv = p.split("=", 2);
                    if (kv.length == 2 && "limit".equalsIgnoreCase(kv[0])) {
                        try { limit = Math.max(1, Math.min(2000, Integer.parseInt(kv[1]))); } catch (Exception ignore) {}
                    }
                }
            }

            try (Connection c = Db.getConnection()) {
                // Query uses your exact column names
                String sql = """
                    SELECT id,
                           UNIX_TIMESTAMP(ts) AS ts_sec,
                           actor_user_id,
                           actor_email,
                           action,
                           target_user_id,
                           target_email,
                           success,
                           ip,
                           details
                    FROM audit_log
                    ORDER BY ts DESC, id DESC
                    LIMIT ?
                """;

                StringBuilder sb = new StringBuilder(4096);
                sb.append("[");
                boolean first = true;

                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setInt(1, limit);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            if (!first) sb.append(",");
                            first = false;

                            long   id       = rs.getLong("id");
                            long   tsSec    = rs.getLong("ts_sec");
                            long   aUserId  = rs.getLong("actor_user_id");
                            String aEmail   = rs.getString("actor_email");
                            String action   = rs.getString("action");
                            Long   tUserId  = (rs.getObject("target_user_id") == null ? null : rs.getLong("target_user_id"));
                            String tEmail   = rs.getString("target_email");
                            boolean ok      = rs.getBoolean("success");
                            String ip       = rs.getString("ip");
                            String details  = rs.getString("details");

                            String tsIso = ISO.format(Instant.ofEpochSecond(tsSec).atOffset(ZoneOffset.UTC));

                            // Map to the GUI field names
                            sb.append("{")
                              .append("\"id\":").append(id).append(",")
                              .append("\"ts\":\"").append(esc(tsIso)).append("\",")
                              .append("\"actorUserId\":").append(aUserId).append(",")
                              .append("\"actorEmail\":\"").append(esc(nz(aEmail))).append("\",")
                              .append("\"action\":\"").append(esc(nz(action))).append("\",")
                              .append("\"targetUserId\":").append(tUserId == null ? "null" : tUserId).append(",")
                              .append("\"targetEmail\":\"").append(esc(nz(tEmail))).append("\",")
                              .append("\"success\":").append(ok).append(",")
                              .append("\"ip\":\"").append(esc(nz(ip))).append("\",")
                              .append("\"details\":\"").append(esc(nz(details))).append("\"")
                              .append("}");
                        }
                    }
                }

                byte[] bytes = sb.append("]").toString().getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                ex.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
            }

        } catch (UnauthorizedException ue) {
            send(ex, 401, "{\"error\":\"unauthorized\"}");
        } catch (Exception e) {
            e.printStackTrace();
            send(ex, 500, "{\"error\":\"server error\"}");
        } finally {
            try { ex.close(); } catch (Exception ignore) {}
        }
    }

    // ----- auth helpers (same style as FilesApi) -----
    private static class UnauthorizedException extends RuntimeException {}

    private static String bearerToken(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null) return null;
        if (h.startsWith("Bearer ")) return h.substring("Bearer ".length()).trim();
        return null;
    }

    private static Long requireUid(HttpExchange ex) {
        String token = bearerToken(ex);
        if (token == null || token.isBlank()) throw new UnauthorizedException();
        try {
            Long uid = UserDao.findUserIdByToken(token);
            if (uid == null || uid <= 0) throw new UnauthorizedException();
            return uid;
        } catch (Exception e) {
            throw new UnauthorizedException();
        }
    }

    // ----- tiny string helpers -----
    private static String nz(String s) { return s == null ? "" : s; }
    private static String safe(String s) { return s == null ? "" : s; }
    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void send(HttpExchange ex, int code, String json) {
        try {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(code, body.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(body); }
        } catch (Exception ignore) {}
    }
}
