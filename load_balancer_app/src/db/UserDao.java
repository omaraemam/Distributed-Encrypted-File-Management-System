// File: load_balancer_app/src/db/UserDao.java

import java.sql.*;
import java.time.*;
import java.util.UUID;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;

public class UserDao {
    private static Connection get() throws Exception {
        return Db.getConnection();
    }

    // --- Basic CRUD / session helpers ---

    public static long createUser(String email, String displayName, String passwordHash) throws Exception {
        String sql = "INSERT INTO users (email, display_name, password_hash) VALUES (?, ?, ?)";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, email);
            ps.setString(2, displayName);
            ps.setString(3, passwordHash);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) return rs.getLong(1);
            }
        }
        throw new RuntimeException("Failed to create user");
    }

    public static class UserRow {
        public long id;
        public String passwordHash;
        public boolean isActive;
        public String role;
        // Optional convenience
        public String email;
        public String displayName;
    }

    public static UserRow findByEmail(String email) throws Exception {
        String sql = "SELECT id, email, display_name, password_hash, is_active, role FROM users WHERE email = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    UserRow u = new UserRow();
                    u.id = rs.getLong("id");
                    u.email = rs.getString("email");
                    u.displayName = rs.getString("display_name");
                    u.passwordHash = rs.getString("password_hash");
                    u.isActive = rs.getBoolean("is_active");
                    u.role = rs.getString("role");
                    return u;
                }
            }
        }
        return null;
    }

    /** Optional helper if you ever need direct lookup by id */
    public static UserRow findById(long id) throws Exception {
        String sql = "SELECT id, email, display_name, password_hash, is_active, role FROM users WHERE id = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    UserRow u = new UserRow();
                    u.id = rs.getLong("id");
                    u.email = rs.getString("email");
                    u.displayName = rs.getString("display_name");
                    u.passwordHash = rs.getString("password_hash");
                    u.isActive = rs.getBoolean("is_active");
                    u.role = rs.getString("role");
                    return u;
                }
            }
        }
        return null;
    }

    public static String createSession(long userId, String ip, String userAgent, int hoursValid) throws Exception {
        String token = UUID.randomUUID().toString().replace("-", "")
                     + UUID.randomUUID().toString().replace("-", "");
        token = token.substring(0, 64); // 64 chars
        LocalDateTime expires = LocalDateTime.now(ZoneOffset.UTC).plusHours(hoursValid);
        String sql = "INSERT INTO sessions (user_id, session_token, ip, user_agent, expires_at) VALUES (?, ?, ?, ?, ?)";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, userId);
            ps.setString(2, token);
            ps.setString(3, ip);
            ps.setString(4, userAgent);
            ps.setTimestamp(5, Timestamp.valueOf(expires));
            ps.executeUpdate();
        }
        return token;
    }

    public static int updateDisplayNameById(long userId, String newDisplayName) throws Exception {
        String sql = "UPDATE users SET display_name = ? WHERE id = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, newDisplayName);
            ps.setLong(2, userId);
            return ps.executeUpdate(); // 0 if not found, 1 if updated
        }
    }

    // === NEW: password update helpers (use password_hash column) ===
    public static int updatePasswordHashById(long userId, String newHash) throws Exception {
        String sql = "UPDATE users SET password_hash = ? WHERE id = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, newHash);
            ps.setLong(2, userId);
            return ps.executeUpdate();
        }
    }

    public static int updatePasswordHashByEmail(String email, String newHash) throws Exception {
        String sql = "UPDATE users SET password_hash = ? WHERE email = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, newHash);
            ps.setString(2, email);
            return ps.executeUpdate();
        }
    }

    // --- HTTP handler (call this from your router in LbServer) ---
    // PUT /users/{id}/display-name   Content-Type: application/json   { "displayName":"New Name" }
    public static void handleUpdateDisplayName(HttpExchange ex) throws IOException {
        if (!"PUT".equals(ex.getRequestMethod())) {
            send405(ex);
            return;
        }

        long userId = extractUserIdFromPath(ex.getRequestURI().getPath()); // /users/{id}/display-name
        if (userId <= 0) {
            sendJson(ex, 400, "{\"error\":\"invalid user id\"}");
            return;
        }
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String newDisplayName = parseJsonField(body, "displayName");
        if (newDisplayName == null || newDisplayName.isBlank()) {
            sendJson(ex, 400, "{\"error\":\"displayName required\"}");
            return;
        }

        try {
            int rows = UserDao.updateDisplayNameById(userId, newDisplayName);
            if (rows > 0) {
                sendJson(ex, 200, "{\"status\":\"ok\"}");
            } else {
                sendJson(ex, 404, "{\"error\":\"user not found\"}");
            }
        } catch (SQLIntegrityConstraintViolationException dup) {
            // Requires a UNIQUE constraint on users.display_name to actually hit this
            sendJson(ex, 409, "{\"error\":\"display name already taken\"}");
        } catch (Exception e) {
            sendJson(ex, 500, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        }
    }

    // --- Small helpers ---

    // 405 helper — advertise the allowed method(s)
    private static void send405(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Allow", "PUT");
        byte[] body = "{\"error\":\"method not allowed\"}".getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(405, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    // JSON sender helper
    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * Extract user id from paths like:
     *   /users/123/display-name
     *   /users/123/displayname
     *   /users/123/display_name
     * Returns -1 if no match.
     */
    private static long extractUserIdFromPath(String path) {
        if (path == null) return -1L;
        Pattern p = Pattern.compile("^/users/(\\d+)/(?:display[-_]?name)$");
        Matcher m = p.matcher(path);
        if (m.matches()) {
            try {
                return Long.parseLong(m.group(1));
            } catch (NumberFormatException ignored) {}
        }
        return -1L;
    }

    // Very small JSON field extractor for {"displayName":"..."} payloads.
    private static String parseJsonField(String json, String key) {
        if (json == null) return null;
        String k = "\"" + key + "\"";
        int i = json.indexOf(k);
        if (i < 0) return null;
        int colon = json.indexOf(':', i + k.length());
        if (colon < 0) return null;

        int j = colon + 1;
        while (j < json.length() && Character.isWhitespace(json.charAt(j))) j++;

        if (j < json.length() && json.charAt(j) == '\"') {
            j++;
            StringBuilder sb = new StringBuilder();
            boolean escaping = false;
            while (j < json.length()) {
                char c = json.charAt(j++);
                if (escaping) {
                    switch (c) {
                        case '\"': sb.append('\"'); break;
                        case '\\': sb.append('\\'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        default: sb.append(c); break;
                    }
                    escaping = false;
                } else if (c == '\\') {
                    escaping = true;
                } else if (c == '\"') {
                    break; // end quote
                } else {
                    sb.append(c);
                }
            }
            return sb.toString().trim();
        }

        // Fallback: unquoted literal until comma or end
        int start = j;
        while (j < json.length() && ",}]".indexOf(json.charAt(j)) == -1) j++;
        return json.substring(start, j).trim();
    }

    // Minimal JSON string escaper for safe JSON output
    private static String escape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b");  break;
                case '\f': sb.append("\\f");  break;
                case '\n': sb.append("\\n");  break;
                case '\r': sb.append("\\r");  break;
                case '\t': sb.append("\\t");  break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int)c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    // === FIX: use real '>' in SQL, not HTML &gt; ===

    public static boolean validateSession(String token) throws Exception {
        String sql = "SELECT 1 FROM sessions WHERE session_token = ? AND expires_at > NOW()";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, token);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Return the user_id for a valid (non-expired) session token; null if not found/expired. */
    public static Long findUserIdByToken(String token) throws Exception {
        String sql = "SELECT user_id FROM sessions WHERE session_token = ? AND expires_at > NOW()";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, token);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("user_id") : null;
            }
        }
    }

    public static String findDisplayNameById(long id) throws Exception {
        String sql = "SELECT display_name FROM users WHERE id = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getString(1);
            }
        }
        return null;
    }

    public static String findEmailById(long id) throws Exception {
        String sql = "SELECT email FROM users WHERE id = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getString(1);
            }
        }
        return null;
    }

    public static String findRoleById(long id) throws Exception {
        String sql = "SELECT role FROM users WHERE id = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public static int updateRoleById(long userId, String newRole) throws Exception {
        String sql = "UPDATE users SET role = ? WHERE id = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, newRole);   // must be "user" or "admin"
            ps.setLong(2, userId);
            return ps.executeUpdate();
        }
    }

    // Add inside UserDao class
    public static String listUsersAsJson() throws Exception {
        String sql = "SELECT id, email, display_name, role, is_active, created_at, updated_at FROM users ORDER BY id ASC";
        StringBuilder sb = new StringBuilder(1024);
        sb.append("[");
        boolean first = true;
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (!first) sb.append(",");
                first = false;
                long id = rs.getLong("id");
                String email = rs.getString("email");
                String display = rs.getString("display_name");
                String role = rs.getString("role");
                boolean active = rs.getBoolean("is_active");
                java.sql.Timestamp ca = rs.getTimestamp("created_at");
                java.sql.Timestamp ua = rs.getTimestamp("updated_at");

                String createdAt = (ca == null) ? "" : ca.toInstant().toString();
                String updatedAt = (ua == null) ? "" : ua.toInstant().toString();

                sb.append("{")
                  .append("\"id\":").append(id).append(",")
                  .append("\"email\":\"").append(escape(email)).append("\",")
                  .append("\"displayName\":\"").append(escape(display)).append("\",")
                  .append("\"role\":\"").append(escape(role)).append("\",")
                  .append("\"isActive\":").append(active).append(",")
                  .append("\"createdAt\":\"").append(escape(createdAt)).append("\",")
                  .append("\"updatedAt\":\"").append(escape(updatedAt)).append("\"")
                  .append("}");
            }
        }
        sb.append("]");
        return sb.toString();
    }

    // Create user with role (default 'user'); returns new id
    public static long adminCreateUser(String email, String displayName, String passwordHash, String role) throws Exception {
        String r = (role == null || role.isBlank()) ? "user" : role.trim().toLowerCase();
        String sql = "INSERT INTO users (email, display_name, password_hash, role) VALUES (?, ?, ?, ?)";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, email);
            ps.setString(2, displayName);
            ps.setString(3, passwordHash);
            ps.setString(4, r);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) return rs.getLong(1);
            }
        }
        throw new RuntimeException("Failed to create user");
    }

    public static int deleteUserById(long userId) throws Exception {
        String sql = "DELETE FROM users WHERE id = ?";
        try (Connection c = get();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, userId);
            return ps.executeUpdate(); // 1 if deleted, 0 if not found
        }
    }
}