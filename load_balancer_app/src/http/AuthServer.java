

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;


import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AuthServer {

    /** Register all HTTP contexts here */
    public static void registerHandlers(HttpServer server) {
        // --------------------------------------------------------------------
        // GET /ping
        // --------------------------------------------------------------------
        server.createContext("/ping", ex -> {
            send(ex, 200, "pong", "text/plain; charset=utf-8");
        });

        // --------------------------------------------------------------------
        // POST /auth/register  { "email": "...", "password": "...", "displayName": "optional" }
        // Returns: { ok, token }
        // --------------------------------------------------------------------
        server.createContext("/auth/register", ex -> {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "", "application/json; charset=utf-8");
                return;
            }
            try {
                String body = read(ex);
                String email = jsonField(body, "email");
                String password = jsonField(body, "password");
                String displayName = safeDefault(jsonFieldOptional(body, "displayName"), email);

                if (isBlank(email) || isBlank(password)) {
                    send(ex, 400, "{\"error\":\"email and password required\"}", "application/json; charset=utf-8");
                    return;
                }

                var existing = UserDao.findByEmail(email);
                if (existing != null) {
                    send(ex, 409, "{\"error\":\"email already registered\"}", "application/json; charset=utf-8");
                    return;
                }

                String hash = PasswordUtil.hash(password);
                long userId = UserDao.createUser(email, displayName, hash);
                String token = UserDao.createSession(userId, getIp(ex), getUA(ex), 24 * 7);

                // AUDIT: REGISTER (success)
                writeAudit(userId, email, "REGISTER", null, null, true, getIp(ex), "Self-register");

                String json = "{\"ok\":true,\"token\":\"" + token + "\"}";
                send(ex, 201, json, "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // --------------------------------------------------------------------
        // POST /auth/login  { "email": "...", "password": "..." }
        // Response includes: { ok, token, id, displayName, role }
        // --------------------------------------------------------------------
        server.createContext("/auth/login", ex -> {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "", "application/json; charset=utf-8");
                return;
            }
            try {
                String body = read(ex);
                String email = jsonField(body, "email");
                String password = jsonField(body, "password");

                if (isBlank(email) || isBlank(password)) {
                    send(ex, 400, "{\"error\":\"email and password required\"}", "application/json; charset=utf-8");
                    return;
                }

                var u = UserDao.findByEmail(email);
                boolean ok = (u != null && u.isActive && PasswordUtil.verify(password, u.passwordHash));
                if (!ok) {
                    // AUDIT: LOGIN_FAIL
                    writeAudit(0L, email, "LOGIN_FAIL", null, null, false, getIp(ex), "Invalid credentials");
                    send(ex, 401, "{\"error\":\"invalid credentials\"}", "application/json; charset=utf-8");
                    return;
                }

                String token = UserDao.createSession(u.id, getIp(ex), getUA(ex), 24 * 7);
                String displayName = UserDao.findDisplayNameById(u.id);
                String role = (u.role != null && !u.role.isBlank()) ? u.role : "user";

                // AUDIT: LOGIN_SUCCESS
                String actorEmail = UserDao.findEmailById(u.id);
                writeAudit(u.id, actorEmail == null ? email : actorEmail, "LOGIN_SUCCESS",
                           null, null, true, getIp(ex), null);

                String json = "{\"ok\":true,\"token\":\"" + token + "\","
                        + "\"id\":" + u.id + ","
                        + "\"displayName\":\"" + escape(displayName != null ? displayName : email) + "\","
                        + "\"role\":\"" + escape(role) + "\"}";
                send(ex, 200, json, "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // --------------------------------------------------------------------
        // GET /auth/me   (Authorization: Bearer <token>)
        // Returns: { ok, id, email, displayName, role }
        // --------------------------------------------------------------------
        server.createContext("/auth/me", ex -> {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "", "application/json; charset=utf-8");
                return;
            }
            try {
                Long uid = requireUid(ex); // 401 if missing/expired
                String email = UserDao.findEmailById(uid);
                String display = UserDao.findDisplayNameById(uid);
                String role = UserDao.findRoleById(uid);

                String json = "{\"ok\":true,\"id\":" + uid
                        + ",\"email\":\"" + escape(email != null ? email : "") + "\""
                        + ",\"displayName\":\"" + escape(display != null ? display : "") + "\""
                        + ",\"role\":\"" + escape(role != null ? role : "user") + "\"}";
                send(ex, 200, json, "application/json; charset=utf-8");
            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // --------------------------------------------------------------------
        // POST /profile/display-name   { "displayName": "..." }  (Authorization: Bearer <token>)
        // --------------------------------------------------------------------
        server.createContext("/profile/display-name", ex -> {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "{\"error\":\"method not allowed\"}", "application/json; charset=utf-8");
                return;
            }
            try {
                Long uid = requireUid(ex); // 401 if missing/invalid token
                String body = read(ex);
                String displayName = jsonField(body, "displayName");
                if (isBlank(displayName)) {
                    send(ex, 400, "{\"error\":\"displayName required\"}", "application/json; charset=utf-8");
                    return;
                }

                int rows = UserDao.updateDisplayNameById(uid, displayName);
                if (rows > 0) {
                    // AUDIT: UPDATE_DISPLAY_NAME
                    String actorEmail = UserDao.findEmailById(uid);
                    writeAudit(uid, actorEmail, "UPDATE_DISPLAY_NAME", uid, actorEmail, true, getIp(ex), "new=" + displayName);

                    String json = "{\"ok\":true,\"displayName\":\"" + escape(displayName) + "\"}";
                    send(ex, 200, json, "application/json; charset=utf-8");
                } else {
                    send(ex, 404, "{\"error\":\"user not found\"}", "application/json; charset=utf-8");
                }
            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // --------------------------------------------------------------------
        // NEW: Password change via token (two routes for GUI fallback)
        // POST /auth/changePassword   body: {"current":"...", "new":"..."}
        // POST /auth/change-password  body: {"current":"...", "new":"..."}
        // --------------------------------------------------------------------
        server.createContext("/auth/changePassword", ex -> handleChangePassword(ex));
        server.createContext("/auth/change-password", ex -> handleChangePassword(ex));

        // --------------------------------------------------------------------
        // NEW: Users router — supports:
        //   PUT /users/{id}/password       body: {"current":"...", "new":"..."}
        //   PUT /users/{id}/display-name   body: {"displayName":"..."}   → forwarded to UserDao.handleUpdateDisplayName
        // --------------------------------------------------------------------
        server.createContext("/users", ex -> {
            if (!"PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "PUT");
                send(ex, 405, "{\"error\":\"method not allowed\"}", "application/json; charset=utf-8");
                return;
            }
            String path = ex.getRequestURI().getPath();
            if (path.matches("^/users/\\d+/password$")) {
                handlePutUserPassword(ex);
                return;
            }
            if (path.matches("^/users/\\d+/(?:display[-_]?name)$")) {
                UserDao.handleUpdateDisplayName(ex);
                return;
            }
            send(ex, 404, "{\"error\":\"not found\"}", "application/json; charset=utf-8");
        });

        // --------------------------------------------------------------------
        // /admin/users : GET=list, POST=create  (Authorization: Bearer <token>)
        // --------------------------------------------------------------------
        server.createContext("/admin/users", ex -> {
            String method = ex.getRequestMethod();
            try {
                requireRole(ex, "admin");
                Long actorId = requireUid(ex);
                String actorEmail = UserDao.findEmailById(actorId);

                if ("GET".equalsIgnoreCase(method)) {
                    // LIST
                    String json = UserDao.listUsersAsJson();

                    // AUDIT: ADMIN_LIST_USERS
                    writeAudit(actorId, actorEmail, "ADMIN_LIST_USERS", null, null, true, getIp(ex), null);

                    send(ex, 200, json, "application/json; charset=utf-8");
                    return;
                }

                if ("POST".equalsIgnoreCase(method)) {
                    // CREATE
                    String body = read(ex);
                    String email = jsonField(body, "email");
                    String password = jsonField(body, "password");
                    String displayName = jsonFieldOptional(body, "displayName");
                    String role = jsonFieldOptional(body, "role");

                    if (email == null || email.isBlank() || password == null || password.isBlank()) {
                        send(ex, 400, "{\"error\":\"email and password required\"}", "application/json; charset=utf-8");
                        return;
                    }
                    if (role != null) {
                        String r = role.trim().toLowerCase();
                        if (!r.equals("user") && !r.equals("admin")) {
                            send(ex, 400, "{\"error\":\"invalid role\"}", "application/json; charset=utf-8");
                            return;
                        }
                    }

                    var existing = UserDao.findByEmail(email);
                    if (existing != null) {
                        send(ex, 409, "{\"error\":\"email already registered\"}", "application/json; charset=utf-8");
                        return;
                    }

                    String hash = PasswordUtil.hash(password);
                    long newId = UserDao.adminCreateUser(
                            email,
                            (displayName == null || displayName.isBlank()) ? email : displayName,
                            hash,
                            (role == null || role.isBlank()) ? "user" : role.trim().toLowerCase()
                    );

                    // AUDIT: ADMIN_CREATE_USER
                    String roleFinal = (role == null || role.isBlank()) ? "user" : role.trim().toLowerCase();
                    writeAudit(actorId, actorEmail, "ADMIN_CREATE_USER",
                              newId, email, true, getIp(ex), "role=" + roleFinal);

                    send(ex, 201, "{\"ok\":true,\"id\":" + newId + "}", "application/json; charset=utf-8");
                    return;
                }

                ex.getResponseHeaders().set("Allow", "GET, POST");
                send(ex, 405, "{\"error\":\"method not allowed\"}", "application/json; charset=utf-8");
            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
            } catch (java.sql.SQLIntegrityConstraintViolationException dup) {
                send(ex, 409, "{\"error\":\"email already registered\"}", "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // --------------------------------------------------------------------
        // POST /admin/users/role   (Authorization: Bearer <token>)
        // Body: { "userId": 123, "role": "admin|user" }
        // --------------------------------------------------------------------
        server.createContext("/admin/users/role", ex -> {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "POST");
                send(ex, 405, "{\"error\":\"method not allowed\"}", "application/json; charset=utf-8");
                return;
            }
            try {
                requireRole(ex, "admin");
                Long actorId = requireUid(ex);
                String actorEmail = UserDao.findEmailById(actorId);

                String body = read(ex);
                Long targetId = jsonFieldLong(body, "userId");
                String newRole = jsonField(body, "role");

                if (targetId == null || newRole == null) {
                    send(ex, 400, "{\"error\":\"userId and role required\"}", "application/json; charset=utf-8");
                    return;
                }
                String r = newRole.trim().toLowerCase();
                if (!r.equals("admin") && !r.equals("user")) {
                    send(ex, 400, "{\"error\":\"invalid role\"}", "application/json; charset=utf-8");
                    return;
                }

                // Block self-change
                if (actorId.equals(targetId)) {
                    writeAudit(actorId, actorEmail, "ADMIN_CHANGE_ROLE_BLOCKED",
                              targetId, actorEmail, false, getIp(ex), "reason=self-change");
                    send(ex, 403, "{\"error\":\"cannot change your own role\"}", "application/json; charset=utf-8");
                    return;
                }

                int rows = UserDao.updateRoleById(targetId, r);
                if (rows > 0) {
                    String targetEmail = UserDao.findEmailById(targetId);
                    writeAudit(actorId, actorEmail, "ADMIN_CHANGE_ROLE",
                              targetId, targetEmail, true, getIp(ex), "newRole=" + r);
                    send(ex, 200, "{\"ok\":true,\"userId\":" + targetId + ",\"role\":\"" + r + "\"}", "application/json; charset=utf-8");
                } else {
                    String targetEmail = UserDao.findEmailById(targetId);
                    writeAudit(actorId, actorEmail, "ADMIN_CHANGE_ROLE_FAIL",
                              targetId, targetEmail, false, getIp(ex), "reason=not-found");
                    send(ex, 404, "{\"error\":\"user not found\"}", "application/json; charset=utf-8");
                }
            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // --------------------------------------------------------------------
        // DELETE /admin/user/{id}
        // --------------------------------------------------------------------
        server.createContext("/admin/user/", ex -> {
            if (!"DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "DELETE");
                send(ex, 405, "{\"error\":\"method not allowed\"}", "application/json; charset=utf-8");
                return;
            }
            try {
                requireRole(ex, "admin");
                Long actorId = requireUid(ex);
                String actorEmail = UserDao.findEmailById(actorId);

                String path = ex.getRequestURI().getPath(); // e.g., /admin/user/123
                Long targetId = parseTrailingId(path);       // matches ^/admin/user/(\d+)$
                if (targetId == null || targetId <= 0) {
                    send(ex, 400, "{\"error\":\"invalid user id\"}", "application/json; charset=utf-8");
                    return;
                }

                // Block self-delete
                if (actorId.equals(targetId)) {
                    writeAudit(actorId, actorEmail, "ADMIN_DELETE_USER_BLOCKED",
                              targetId, actorEmail, false, getIp(ex), "reason=self-delete");
                    send(ex, 403, "{\"error\":\"cannot delete your own account\"}", "application/json; charset=utf-8");
                    return;
                }

                String targetEmail = UserDao.findEmailById(targetId);

                int rows = UserDao.deleteUserById(targetId);
                if (rows > 0) {
                    writeAudit(actorId, actorEmail, "ADMIN_DELETE_USER",
                              targetId, targetEmail, true, getIp(ex), null);
                    send(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8");
                } else {
                    writeAudit(actorId, actorEmail, "ADMIN_DELETE_USER_FAIL",
                              targetId, targetEmail, false, getIp(ex), "reason=not-found");
                    send(ex, 404, "{\"error\":\"user not found\"}", "application/json; charset=utf-8");
                }
            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // --------------------------------------------------------------------
        // NEW (for GUI sync): minimal endpoints only
        // --------------------------------------------------------------------

        // GET /users/me  -> { "email": "...", "role": "..." }
        server.createContext("/users/me", ex -> {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "", "application/json; charset=utf-8");
                return;
            }
            try {
                Long uid = requireUid(ex);
                String email = UserDao.findEmailById(uid);
                String role  = UserDao.findRoleById(uid);
                String json = "{\"email\":\"" + escape(email != null ? email : "") + "\","
                             + "\"role\":\""  + escape(role  != null ? role  : "user") + "\"}";
                send(ex, 200, json, "application/json; charset=utf-8");
            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // GET /users/list (admin-only)
        server.createContext("/users/list", ex -> {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "", "application/json; charset=utf-8");
                return;
            }
            try {
                requireRole(ex, "admin");

                String sql = "SELECT id, email, role, UNIX_TIMESTAMP(updated_at) AS updated_at "
                           + "FROM users ORDER BY email";

                java.util.List<String> rows = new java.util.ArrayList<>();
                try (java.sql.Connection c = Db.getConnection();
                     java.sql.PreparedStatement ps = c.prepareStatement(sql);
                     java.sql.ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        int id = rs.getInt("id");
                        String email = rs.getString("email");
                        String role  = rs.getString("role");
                        long updated = rs.getLong("updated_at");
                        String obj = "{\"id\":" + id
                                + ",\"email\":\"" + escape(email) + "\""
                                + ",\"role\":\"" + escape(role != null ? role : "user") + "\""
                                + ",\"updated_at\":" + updated + "}";
                        rows.add(obj);
                    }
                }
                StringBuilder sb = new StringBuilder();
                sb.append("[");
                for (int i = 0; i < rows.size(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append(rows.get(i));
                }
                sb.append("]");
                send(ex, 200, sb.toString(), "application/json; charset=utf-8");
            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // --------------------------------------------------------------------
        // GET /admin/logs?limit=200  (admin-only)
        // --------------------------------------------------------------------
        server.createContext("/admin/logs", ex -> {
            try {
                if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                    ex.getResponseHeaders().set("Allow", "GET");
                    send(ex, 405, "{\"error\":\"method not allowed\"}", "application/json; charset=utf-8");
                    return;
                }
                requireRole(ex, "admin");
                int limit = 200;
                String qs = ex.getRequestURI().getQuery();
                if (qs != null) {
                    for (String p : qs.split("&")) {
                        String[] kv = p.split("=", 2);
                        if (kv.length == 2 && "limit".equalsIgnoreCase(kv[0])) {
                            try { limit = Integer.parseInt(kv[1]); } catch (Exception ignore) {}
                        }
                    }
                }
                final int limitFinal = Math.max(1, Math.min(2000, limit));

                try (java.sql.Connection c = Db.getConnection();
                     java.sql.Statement st = c.createStatement()) {
                    st.executeUpdate(
                        "CREATE TABLE IF NOT EXISTS audit_log (" +
                        "  id BIGINT PRIMARY KEY AUTO_INCREMENT," +
                        "  ts TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                        "  actor_user_id BIGINT NOT NULL," +
                        "  actor_email VARCHAR(255) NOT NULL," +
                        "  action VARCHAR(128) NOT NULL," +
                        "  target_user_id BIGINT NULL," +
                        "  target_email VARCHAR(255) NULL," +
                        "  success TINYINT(1) NOT NULL," +
                        "  ip VARCHAR(64) NULL," +
                        "  details TEXT NULL," +
                        "  INDEX idx_ts (ts)," +
                        "  INDEX idx_actor (actor_user_id)," +
                        "  INDEX idx_action (action)" +
                        ")"
                    );
                }

                String sql =
                    "SELECT id, ts, actor_user_id, actor_email, action, " +
                    "       target_user_id, target_email, success, ip, details " +
                    "FROM audit_log " +
                    "ORDER BY ts DESC, id DESC " +
                    "LIMIT ?";

                StringBuilder sb = new StringBuilder(4096);
                sb.append("[");
                boolean first = true;

                try (java.sql.Connection c = Db.getConnection();
                     java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setInt(1, limitFinal);
                    try (java.sql.ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            if (!first) sb.append(",");
                            first = false;

                            long id              = rs.getLong("id");
                            java.sql.Timestamp t = rs.getTimestamp("ts");
                            String tsIso         = (t == null ? "" : t.toInstant().toString());

                            long actorUserId     = rs.getLong("actor_user_id");
                            String actorEmail    = rs.getString("actor_email");
                            String action        = rs.getString("action");

                            Object tgtIdObj      = rs.getObject("target_user_id");
                            Long targetUserId    = (tgtIdObj == null ? null : rs.getLong("target_user_id"));
                            String targetEmail   = rs.getString("target_email");

                            boolean success      = rs.getBoolean("success");
                            String ip            = rs.getString("ip");
                            String details       = rs.getString("details");

                            sb.append("{")
                              .append("\"id\":").append(id).append(",")
                              .append("\"ts\":\"").append(escape(tsIso)).append("\",")
                              .append("\"actorUserId\":").append(actorUserId).append(",")
                              .append("\"actorEmail\":\"").append(escape(actorEmail)).append("\",")
                              .append("\"action\":\"").append(escape(action)).append("\",")
                              .append("\"targetUserId\":").append(targetUserId == null ? "null" : targetUserId).append(",")
                              .append("\"targetEmail\":").append(targetEmail == null ? "null" : "\"" + escape(targetEmail) + "\"").append(",")
                              .append("\"success\":").append(success).append(",")
                              .append("\"ip\":\"").append(escape(ip)).append("\",")
                              .append("\"details\":").append(details == null ? "null" : "\"" + escape(details) + "\"")
                              .append("}");
                        }
                    }
                }

                sb.append("]");
                send(ex, 200, sb.toString(), "application/json; charset=utf-8");

            } catch (UnauthorizedException ue) {
                send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
            }
        });

        // --------------------------------------------------------------------
        // (Add more contexts here if needed)
        // --------------------------------------------------------------------
    }

    // ========================================================================
    // NEW: handlers for password change
    // ========================================================================

    // POST /auth/changePassword or /auth/change-password
    private static void handleChangePassword(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.getResponseHeaders().set("Allow", "POST");
            send(ex, 405, "{\"error\":\"method not allowed\"}", "application/json; charset=utf-8");
            return;
        }
        try {
            Long uid = requireUid(ex); // must be logged in
            String email = UserDao.findEmailById(uid);
            if (email == null || email.isBlank()) {
                send(ex, 404, "{\"error\":\"user not found\"}", "application/json; charset=utf-8");
                return;
            }
            String body = read(ex);
            String current = jsonField(body, "current");
            String next    = jsonField(body, "new");
            if (current == null || next == null) {
                send(ex, 400, "{\"error\":\"missing_fields\"}", "application/json; charset=utf-8");
                return;
            }

            var u = UserDao.findByEmail(email);
            if (u == null || !PasswordUtil.verify(current, u.passwordHash)) {
                send(ex, 401, "{\"error\":\"invalid_current_password\"}", "application/json; charset=utf-8");
                return;
            }

            String newHash = PasswordUtil.hash(next);
            int rows = UserDao.updatePasswordHashById(uid, newHash);
            if (rows > 0) {
                writeAudit(uid, email, "CHANGE_PASSWORD", uid, email, true, getIp(ex), null);
                send(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8");
            } else {
                send(ex, 500, "{\"error\":\"update_failed\"}", "application/json; charset=utf-8");
            }
        } catch (UnauthorizedException ue) {
            send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
        } catch (Exception e) {
            e.printStackTrace();
            send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
        }
    }

    // PUT /users/{id}/password  body: {"current":"...", "new":"..."}
    private static void handlePutUserPassword(HttpExchange ex) throws IOException {
        try {
            if (!"PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "PUT");
                send(ex, 405, "{\"error\":\"method not allowed\"}", "application/json; charset=utf-8");
                return;
            }

            String path = ex.getRequestURI().getPath();
            Matcher m = Pattern.compile("^/users/(\\d+)/password$").matcher(path);
            if (!m.matches()) {
                send(ex, 404, "{\"error\":\"not found\"}", "application/json; charset=utf-8");
                return;
            }
            long userId = Long.parseLong(m.group(1));

            // Enforce actor is the same user (or admin); here we allow only self-change
            Long actorId = requireUid(ex);
            if (!actorId.equals(userId)) {
                send(ex, 403, "{\"error\":\"forbidden\"}", "application/json; charset=utf-8");
                return;
            }

            String body = read(ex);
            String current = jsonField(body, "current");
            String next    = jsonField(body, "new");
            if (current == null || next == null) {
                send(ex, 400, "{\"error\":\"missing_fields\"}", "application/json; charset=utf-8");
                return;
            }

            String email = UserDao.findEmailById(userId);
            var u = (email == null ? null : UserDao.findByEmail(email));
            if (u == null || !PasswordUtil.verify(current, u.passwordHash)) {
                send(ex, 401, "{\"error\":\"invalid_current_password\"}", "application/json; charset=utf-8");
                return;
            }

            String newHash = PasswordUtil.hash(next);
            int rows = UserDao.updatePasswordHashById(userId, newHash);
            if (rows > 0) {
                writeAudit(actorId, email, "CHANGE_PASSWORD", userId, email, true, getIp(ex), null);
                send(ex, 200, "{\"ok\":true}", "application/json; charset=utf-8");
            } else {
                send(ex, 500, "{\"error\":\"update_failed\"}", "application/json; charset=utf-8");
            }
        } catch (UnauthorizedException ue) {
            send(ex, 401, "{\"error\":\"unauthorized\"}", "application/json; charset=utf-8");
        } catch (Exception e) {
            e.printStackTrace();
            send(ex, 500, "{\"error\":\"server error\"}", "application/json; charset=utf-8");
        }
    }

    // ========================================================================
    // Helpers (unchanged from your version)
    // ========================================================================

    private static class UnauthorizedException extends RuntimeException {}

    private static String read(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void send(HttpExchange ex, int code, String body, String contentType) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(code, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
    }

    private static String getIp(HttpExchange ex) {
        return ex.getRemoteAddress().getAddress().getHostAddress();
    }

    private static String getUA(HttpExchange ex) {
        String ua = ex.getRequestHeaders().getFirst("User-Agent");
        return ua == null ? "" : ua;
    }

    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }

    private static String safeDefault(String v, String d) { return (v == null || v.isBlank()) ? d : v; }

    /** Simple string field extractor: "key": "value" */
    private static String jsonField(String json, String key) {
        if (json == null) return null;
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        if (m.find()) return m.group(1);
        return null;
    }

    private static String jsonFieldOptional(String json, String key) {
        return jsonField(json, key);
    }

    /** Numeric integer field extractor: "key": 123 */
    private static Long jsonFieldLong(String json, String key) {
        if (json == null) return null;
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
        if (m.find()) return Long.parseLong(m.group(1));
        return null;
    }

    private static String bearerToken(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null) return null;
        if (h.startsWith("Bearer ")) return h.substring("Bearer ".length()).trim();
        return null;
    }

    /** Returns uid from bearer token or throws UnauthorizedException */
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

    /** Enforce that the current user has one of the allowed roles (DB uses lowercase "user"|"admin") */
    private static void requireRole(HttpExchange ex, String... allowed) {
        Long uid = requireUid(ex); // throws UnauthorizedException if invalid
        try {
            String r = UserDao.findRoleById(uid);
            String role = (r == null) ? "" : r.trim().toLowerCase();
            for (String a : allowed) {
                if (role.equals(a.toLowerCase())) return; // allowed
            }
            throw new UnauthorizedException();
        } catch (UnauthorizedException ue) {
            throw ue;
        } catch (Exception e) {
            throw new UnauthorizedException();
        }
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    // Parses /admin/user/{id}
    private static Long parseTrailingId(String path) {
        if (path == null) return null;
        Matcher m = Pattern.compile("^/admin/user/(\\d+)$").matcher(path);
        if (m.matches()) {
            try { return Long.parseLong(m.group(1)); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    /** Write an audit row to audit_log (singular) with your columns */
    private static void writeAudit(long actorId, String actorEmail, String action,
                                   Long targetUserId, String targetEmail,
                                   boolean success, String ip, String details) {
        try (java.sql.Connection c = Db.getConnection();
             java.sql.PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO audit_log(" +
                    "  actor_user_id, actor_email, action, target_user_id, target_email, success, ip, details" +
                    ") VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
             )) {
            ps.setLong(1, actorId);
            ps.setString(2, actorEmail == null ? "" : actorEmail);
            ps.setString(3, action == null ? "" : action);
            if (targetUserId == null) ps.setObject(4, null); else ps.setLong(4, targetUserId);
            if (targetEmail == null || targetEmail.isBlank()) ps.setObject(5, null); else ps.setString(5, targetEmail);
            ps.setBoolean(6, success);
            ps.setString(7, ip == null ? "" : ip);
            ps.setString(8, details);
            ps.executeUpdate();
        } catch (Exception ignore) {}
    }
}