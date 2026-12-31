import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Endpoints:
 *  - GET    /api/shared-with-me
 *  - GET    /api/shares?ownerId=<id>
 *  - POST   /api/shares        { "fileId":<long>, "targetUserId":<long>, "canRead":true|false, "canWrite":true|false }
 *  - DELETE /api/shares/{fileId}?targetUserId=<id>
 *
 * Rules:
 *  - Identify recipients by userId (PK).
 *  - write => read (reject write-only grants).
 *  - Only the file owner can grant/update/revoke shares.
 *  - FilesApi auth is unchanged; this API is separate.
 *  - Audit (Option A): SHARE_GRANT / SHARE_UPDATE / SHARE_REVOKE
 *      * target = recipient user (id + email)
 *      * details = "fileId=..;filename=..;canRead=..;canWrite=.."
 */
public class SharesApi {

    public static void register(HttpServer server) {
        try { server.removeContext("/api/shared-with-me"); } catch (Exception ignore) {}
        try { server.removeContext("/api/shares"); } catch (Exception ignore) {}
        try { server.removeContext("/api/shares/"); } catch (Exception ignore) {}

        server.createContext("/api/shared-with-me", ex -> {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "GET");
                send(ex, 405, "{\"error\":\"method not allowed\"}");
                return;
            }
            try {
                Long actorId = requireUid(ex);
                ShareDao.ensureSchema();
                String json = ShareDao.listSharedWithUserJson(actorId);
                sendOk(ex, json);
            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}");
            }
        });

        // Collection endpoint for list & create/update
        server.createContext("/api/shares", ex -> {
            String method = ex.getRequestMethod();
            try {
                Long actorId = requireUid(ex);
                ShareDao.ensureSchema();

                if ("GET".equalsIgnoreCase(method)) {
                    long ownerId = parseLongQuery(ex, "ownerId", -1L);
                    if (ownerId <= 0) ownerId = actorId;
                    String role = safe(UserDao.findRoleById(actorId));
                    role = role.isBlank() ? "user" : role.toLowerCase();

                    if (!"admin".equals(role) && actorId.longValue() != ownerId) {
                        send(ex, 403, "{\"error\":\"forbidden\"}");
                        return;
                    }
                    String json = ShareDao.listSharesForOwnerJson(ownerId);
                    sendOk(ex, json);
                    return;
                }

                if ("POST".equalsIgnoreCase(method)) {
                    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    Long fileId       = jsonLong(body, "fileId");
                    Long targetUserId = jsonLong(body, "targetUserId");
                    Boolean canRead   = jsonBool(body, "canRead");
                    Boolean canWrite  = jsonBool(body, "canWrite");

                    if (fileId == null || targetUserId == null || canRead == null || canWrite == null) {
                        send(ex, 400, "{\"error\":\"fileId, targetUserId, canRead, canWrite are required\"}");
                        return;
                    }
                    if (!canRead && canWrite) {
                        send(ex, 400, "{\"error\":\"write requires read\"}");
                        return;
                    }
                    if (!canRead && !canWrite) {
                        send(ex, 400, "{\"error\":\"nothing to share; use DELETE to revoke\"}");
                        return;
                    }

                    FileDao fd = new FileDao();
                    FileDao.FileRow fr = fd.findById(fileId);
                    if (fr == null) { send(ex, 404, "{\"error\":\"file not found\"}"); return; }
                    if (fr.ownerId != actorId) { send(ex, 403, "{\"error\":\"forbidden: only owner can share\"}"); return; }

                    String outcome = ShareDao.upsertShare(actorId, fileId, targetUserId, canRead, canWrite);

                    // AUDIT Option A (recipient-centric)
                    String recipientEmail = safe(UserDao.findEmailById(targetUserId));
                    String details = "fileId=" + fileId + ";filename=" + safe(fr.filename)
                                   + ";canRead=" + canRead + ";canWrite=" + canWrite;
                    String action = "inserted".equals(outcome) ? "SHARE_GRANT" : "SHARE_UPDATE";
                    Audit.fileOpWithIp(actorId, action, targetUserId, recipientEmail, true, details, getIp(ex));

                    sendOk(ex, "{\"ok\":true,\"status\":\"" + outcome + "\"}");
                    return;
                }

                ex.getResponseHeaders().set("Allow", "GET, POST");
                send(ex, 405, "{\"error\":\"method not allowed\"}");

            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}");
            }
        });

        // Item endpoint for revoke: /api/shares/{fileId}?targetUserId=N
        server.createContext("/api/shares/", ex -> {
            if (!"DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "DELETE");
                send(ex, 405, "{\"error\":\"method not allowed\"}");
                return;
            }
            try {
                Long actorId = requireUid(ex);
                String path = ex.getRequestURI().getPath(); // /api/shares/{fileId}
                String tail = path.substring("/api/shares/".length()).trim();
                long fileId;
                try { fileId = Long.parseLong(tail); }
                catch (NumberFormatException nfe) { send(ex, 400, "{\"error\":\"invalid file id\"}"); return; }

                Long targetUserId = parseLongQuery(ex, "targetUserId", null);
                if (targetUserId == null) { send(ex, 400, "{\"error\":\"targetUserId required\"}"); return; }

                FileDao fd = new FileDao();
                FileDao.FileRow fr = fd.findById(fileId);
                if (fr == null) { send(ex, 404, "{\"error\":\"file not found\"}"); return; }
                if (fr.ownerId != actorId) { send(ex, 403, "{\"error\":\"forbidden: only owner can revoke\"}"); return; }

                ShareDao.ensureSchema();
                boolean ok = ShareDao.revokeShare(actorId, fileId, targetUserId);

                String recipientEmail = safe(UserDao.findEmailById(targetUserId));
                String details = "fileId=" + fileId + ";filename=" + safe(fr.filename);
                Audit.fileOpWithIp(actorId, "SHARE_REVOKE", targetUserId, recipientEmail, ok, details, getIp(ex));

                sendOk(ex, "{\"ok\":" + ok + "}");
            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}");
            }
        });

        System.out.println("[HTTP] SharesApi mounted: /api/shared-with-me, /api/shares");
    }

    // ----------------------------------------------------------
    // Helpers (same style as your files)
    // ----------------------------------------------------------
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

    private static void sendOk(HttpExchange ex, String json) throws IOException {
        send(ex, 200, json);
    }

    private static void send(HttpExchange ex, int code, String json) throws IOException {
        byte[] data = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
    }

    private static String safe(String s) { return s == null ? "" : s; }

    private static String getIp(HttpExchange ex) {
        try { return ex.getRemoteAddress().getAddress().getHostAddress(); } catch (Exception e) { return ""; }
    }

    private static Long parseLongQuery(HttpExchange ex, String key, Long def) {
        String qs = ex.getRequestURI().getQuery();
        if (qs == null) return def;
        for (String p : qs.split("&")) {
            String[] kv = p.split("=", 2);
            if (kv.length == 2 && key.equalsIgnoreCase(kv[0])) {
                try { return Long.parseLong(kv[1]); } catch (Exception ignore) {}
            }
        }
        return def;
    }

    private static Long jsonLong(String body, String key) {
        if (body == null) return null;
        String pattern = "\"" + key + "\"\\s*:\\s*(\\d+)";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pattern).matcher(body);
        if (m.find()) return Long.parseLong(m.group(1));
        return null;
    }

    private static Boolean jsonBool(String body, String key) {
        if (body == null) return null;
        String pattern = "\"" + key + "\"\\s*:\\s*(true|false)";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pattern).matcher(body);
        if (m.find()) return Boolean.parseBoolean(m.group(1));
        return null;
    }
}