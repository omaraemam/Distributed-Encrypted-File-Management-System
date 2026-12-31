import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Connection;

/**
 * Audit log DAO for table `audit_log` (singular)
 * Columns:
 *   id BIGINT PK AUTO_INCREMENT
 *   ts TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
 *   actor_user_id BIGINT NOT NULL
 *   actor_email   VARCHAR(255) NOT NULL
 *   action        VARCHAR(128) NOT NULL
 *   target_user_id BIGINT NULL
 *   target_email   VARCHAR(255) NULL
 *   success        TINYINT(1) NOT NULL
 *   ip             VARCHAR(64) NULL
 *   details        TEXT NULL
 */
public class AuditLogDao {

    /** Ensure table exists (safe to call before writes/reads) */
    public static void ensureSchema(Connection c) throws Exception {
        String ddl =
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
            ")";
        try (Statement st = c.createStatement()) {
            st.executeUpdate(ddl);
        }
    }

    /**
     * Write an audit event into `audit_log`.
     * @param c              Connection (already open)
     * @param actorUserId    who performed the action
     * @param actorEmail     email of actor (optional; pass "" if unknown)
     * @param action         e.g., FILE_CREATE, FILE_WRITE, FILE_DELETE
     * @param targetUserId   optional (impacted user/file owner id)
     * @param targetEmail    optional (we put filename here for human readability)
     * @param success        outcome (true on request-accept; completion logs can reflect final status)
     * @param ip             remote IP (null for MQTT flows)
     * @param details        extra info (e.g., stage=requested, sizeBytes=..., etc.)
     */
    public static void log(Connection c,
                           long actorUserId, String actorEmail, String action,
                           Long targetUserId, String targetEmail,
                           boolean success, String ip, String details) throws Exception {
        ensureSchema(c);
        String sql = "INSERT INTO audit_log(" +
                     " actor_user_id, actor_email, action, target_user_id, target_email, success, ip, details" +
                     ") VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, actorUserId);
            ps.setString(2, safe(actorEmail));
            ps.setString(3, safe(action));
            if (targetUserId == null) ps.setObject(4, null); else ps.setLong(4, targetUserId);
            if (targetEmail == null || targetEmail.isBlank()) ps.setObject(5, null); else ps.setString(5, targetEmail);
            ps.setBoolean(6, success);
            ps.setString(7, safe(ip));
            ps.setString(8, details);
            ps.executeUpdate();
        }
    }

    /** Optional: JSON list (not used by AdminLogsApi now). */
    public static String listAsJson(Connection c, int limit) throws Exception {
        ensureSchema(c);
        if (limit < 1) limit = 1;
        if (limit > 2000) limit = 2000;

        String sql = "SELECT id, UNIX_TIMESTAMP(ts) AS ts, actor_user_id, actor_email, action," +
                     "       target_user_id, target_email, success, ip, details " +
                     "FROM audit_log " +
                     "ORDER BY ts DESC, id DESC " +
                     "LIMIT ?";
        StringBuilder sb = new StringBuilder(4096);
        sb.append("[");
        boolean first = true;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!first) sb.append(",");
                    first = false;

                    long id           = rs.getLong("id");
                    long ts           = rs.getLong("ts");
                    long actorUserId  = rs.getLong("actor_user_id");
                    String actorEmail = rs.getString("actor_email");
                    String action     = rs.getString("action");
                    Long targetUserId = (rs.getObject("target_user_id") == null ? null : rs.getLong("target_user_id"));
                    String targetEmail= rs.getString("target_email");
                    boolean success   = rs.getBoolean("success");
                    String ip         = rs.getString("ip");
                    String details    = rs.getString("details");

                    sb.append("{")
                      .append("\"id\":").append(id).append(",")
                      .append("\"ts\":").append(ts).append(",")
                      .append("\"actorUserId\":").append(actorUserId).append(",")
                      .append("\"actorEmail\":\"").append(esc(actorEmail)).append("\",")
                      .append("\"action\":\"").append(esc(action)).append("\",")
                      .append("\"targetUserId\":").append(targetUserId == null ? "null" : targetUserId).append(",")
                      .append("\"targetEmail\":").append(targetEmail == null ? "null" : "\"" + esc(targetEmail) + "\"").append(",")
                      .append("\"success\":").append(success).append(",")
                      .append("\"ip\":\"").append(esc(ip)).append("\",")
                      .append("\"details\":").append(details == null ? "null" : "\"" + esc(details) + "\"")
                      .append("}");
                }
            }
        }
        sb.append("]");
        return sb.toString();
    }

    // helpers
    private static String safe(String s) { return s == null ? "" : s; }
    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}