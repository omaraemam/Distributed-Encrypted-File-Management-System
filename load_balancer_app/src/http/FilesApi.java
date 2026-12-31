import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.nio.charset.StandardCharsets;

public class FilesApi {

    public static void register(HttpServer server) {

        // Collection: /api/files?ownerId=...  (GET only)
        server.createContext("/api/files", ex -> {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "GET");
                send(ex, 405, "{\"error\":\"method not allowed\"}");
                return;
            }
            try {
                Long actorId = requireUid(ex); // throws if token missing/invalid

                long ownerId = parseOwnerId(ex);
                if (ownerId <= 0) ownerId = actorId;

                String role = safe(UserDao.findRoleById(actorId));
                role = role.isBlank() ? "user" : role.toLowerCase();

                // Non-admins can only see themselves
                if (!"admin".equals(role) && actorId.longValue() != ownerId) {
                    send(ex, 403, "{\"error\":\"forbidden\"}");
                    return;
                }

                FileDao fd = new FileDao();
                if (!fd.userExists(ownerId)) {
                    send(ex, 404, "{\"error\":\"owner not found\"}");
                    return;
                }

                var rows = fd.listByOwner(ownerId);
                String json = FileDao.filesToJson(rows);
                sendOk(ex, json);

            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}");
            }
        });

        // Item routes: /api/files/{id}
        server.createContext("/api/files/", ex -> {
            String method = ex.getRequestMethod();
            try {
                Long actorId = requireUid(ex); // throws if token missing/invalid
                String role = safe(UserDao.findRoleById(actorId));
                role = role.isBlank() ? "user" : role.toLowerCase();

                String path = ex.getRequestURI().getPath(); // e.g., /api/files/17
                String idStr = path.substring("/api/files/".length()).trim();
                if (idStr.isEmpty()) {
                    ex.getResponseHeaders().set("Allow", "GET, PUT");
                    send(ex, 400, "{\"error\":\"missing id\"}");
                    return;
                }
                long fileId;
                try { fileId = Long.parseLong(idStr); }
                catch (NumberFormatException nfe) {
                    ex.getResponseHeaders().set("Allow", "GET, PUT");
                    send(ex, 400, "{\"error\":\"invalid id\"}");
                    return;
                }

                FileDao fd = new FileDao();
                FileDao.FileRow r = fd.findById(fileId);
                if (r == null ) {
                    send(ex, 404, "{\"error\":\"not found\"}");
                    return;
                }

                // RBAC: non-admin must be the owner
                if (!"admin".equals(role) && r.ownerId != actorId) {
                    send(ex, 403, "{\"error\":\"forbidden\"}");
                    return;
                }

                if ("GET".equalsIgnoreCase(method)) {
                    String json = FileDao.fileToJson(r);
                    sendOk(ex, json);
                    return;
                }

                if ("PUT".equalsIgnoreCase(method)) {
                    // Expect JSON body: {"sizeBytes":1234}
                    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    UpdateReq req = null;
                    try {
                        req = JsonUtil.fromJson(body, UpdateReq.class);
                    } catch (Exception ignore) {}

                    long sizeBytes = (req != null && req.sizeBytes != null) ? req.sizeBytes : r.sizeBytes;
                    fd.updateSizeAndUpdatedAt(fileId, sizeBytes);

                    // [AUDIT] metadata update (sizeBytes after WRITE)
                    Audit.fileOp(actorId, "FILE_METADATA_UPDATE", fileId, r.filename, true, "sizeBytes=" + sizeBytes);

                    sendOk(ex, "{\"status\":\"OK\"}");
                    return;
                }

                ex.getResponseHeaders().set("Allow", "GET, PUT");
                send(ex, 405, "{\"error\":\"method not allowed\"}");

            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}");
            }
        });
    }

    // ------- tiny DTO for PUT body -------
    static class UpdateReq {
        public Long sizeBytes;
    }

    // ------- helpers (same style as your existing file) -------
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

    private static long parseOwnerId(HttpExchange ex) {
        String qs = ex.getRequestURI().getQuery();
        if (qs == null) return -1L;
        for (String p : qs.split("&")) {
            String[] kv = p.split("=", 2);
            if (kv.length == 2 && "ownerId".equalsIgnoreCase(kv[0])) {
                try { return Long.parseLong(kv[1]); } catch (Exception ignore) {}
            }
        }
        return -1L;
    }

    private static String safe(String s) { return s == null ? "" : s; }

    private static void sendOk(HttpExchange ex, String json) throws java.io.IOException {
        byte[] body = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(200, body.length);
        try (var os = ex.getResponseBody()) { os.write(body); }
    }
    private static void send(HttpExchange ex, int code, String json) throws java.io.IOException {
        byte[] body = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, body.length);
        try (var os = ex.getResponseBody()) { os.write(body); }
    }
}