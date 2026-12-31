import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * ShareDao
 *
 * - Enforces owner-only upsert/revoke.
 * - "write implies read".
 * - Adds handy helpers for read/write access checks (owner-or-shared).
 * - Keeps JSON list builders used by your GUI.
 *
 * Schema notes:
 *   - uq_file_user prevents duplicates.
 *   - idx_shared_user speeds "files shared with me".
 *   - NEW idx_file_id speeds deletes/revokes and owner views.
 */
public class ShareDao {

    // ---------------------------------------------------------------------
    // Schema
    // ---------------------------------------------------------------------
    public static void ensureSchema() throws Exception {
        try (Connection c = Db.getConnection();
             Statement st = c.createStatement()) {
            st.execute("""
                CREATE TABLE IF NOT EXISTS shares (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT,
                  file_id BIGINT NOT NULL,
                  shared_with_user_id BIGINT NOT NULL,
                  can_read TINYINT(1) NOT NULL DEFAULT 0,
                  can_write TINYINT(1) NOT NULL DEFAULT 0,
                  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE KEY uq_file_user (file_id, shared_with_user_id),
                  KEY idx_shared_user (shared_with_user_id),
                  KEY idx_file_id (file_id)
                )
            """);
            // Optional FKs (commented to avoid engine/perm surprises)
            // st.execute("ALTER TABLE shares ADD CONSTRAINT fk_shares_file FOREIGN KEY (file_id) REFERENCES files(id) ON DELETE CASCADE");
            // st.execute("ALTER TABLE shares ADD CONSTRAINT fk_shares_user FOREIGN KEY (shared_with_user_id) REFERENCES users(id) ON DELETE CASCADE");
        }
    }

    // ---------------------------------------------------------------------
    // Core operations
    // ---------------------------------------------------------------------

    /** Returns the owner_id of file, or -1 if not found. */
    public static long findOwnerIdByFileId(long fileId) throws Exception {
        String sql = "SELECT owner_id FROM files WHERE id = ? LIMIT 1";
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        }
    }

    /** Returns filename for a file id (or null). */
    public static String findFilenameByFileId(long fileId) throws Exception {
        String sql = "SELECT filename FROM files WHERE id = ? LIMIT 1";
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Enforce: write => read; owner-only can upsert. Returns "inserted" | "updated". */
    public static String upsertShare(long ownerId, long fileId, long targetUserId, boolean canRead, boolean canWrite) throws Exception {
        long fileOwner = findOwnerIdByFileId(fileId);
        if (fileOwner <= 0 || fileOwner != ownerId) {
            throw new IllegalStateException("forbidden: not owner of file");
        }
        if (canWrite && !canRead) {
            throw new IllegalArgumentException("write requires read");
        }

        // Try update first
        String upd = "UPDATE shares SET can_read=?, can_write=? WHERE file_id=? AND shared_with_user_id=?";
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(upd)) {
            ps.setBoolean(1, canRead);
            ps.setBoolean(2, canWrite);
            ps.setLong(3, fileId);
            ps.setLong(4, targetUserId);
            int n = ps.executeUpdate();
            if (n > 0) return "updated";
        }

        // Insert
        String ins = "INSERT INTO shares(file_id, shared_with_user_id, can_read, can_write) VALUES (?,?,?,?)";
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(ins)) {
            ps.setLong(1, fileId);
            ps.setLong(2, targetUserId);
            ps.setBoolean(3, canRead);
            ps.setBoolean(4, canWrite);
            ps.executeUpdate();
            return "inserted";
        }
    }

    /** Owner-only revoke; returns true if a row was removed. */
    public static boolean revokeShare(long ownerId, long fileId, long targetUserId) throws Exception {
        long fileOwner = findOwnerIdByFileId(fileId);
        if (fileOwner <= 0 || fileOwner != ownerId) {
            throw new IllegalStateException("forbidden: not owner of file");
        }
        String sql = "DELETE FROM shares WHERE file_id=? AND shared_with_user_id=?";
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, fileId);
            ps.setLong(2, targetUserId);
            return ps.executeUpdate() > 0;
        }
    }

    /** Delete all shares for a file (used before hard-delete) */
    public static int deleteAllSharesByFileId(long fileId) throws Exception {
        String sql = "DELETE FROM shares WHERE file_id=?";
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, fileId);
            return ps.executeUpdate();
        }
    }

    public static final class Perms {
        public final boolean canRead, canWrite;
        public Perms(boolean r, boolean w) { this.canRead = r; this.canWrite = w; }
    }

    /** Permissions for actor on file, or null if not shared. */
    public static Perms getPermissions(long actorUserId, long fileId) throws Exception {
        String sql = "SELECT can_read, can_write FROM shares WHERE file_id=? AND shared_with_user_id=? LIMIT 1";
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, fileId);
            ps.setLong(2, actorUserId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return new Perms(rs.getBoolean(1), rs.getBoolean(2));
                return null;
            }
        }
    }

    // ---------------------------------------------------------------------
    // Convenience access checks (owner OR shared)
    // ---------------------------------------------------------------------

    /** True if actor is the owner OR has can_read share. */
    public static boolean hasReadAccess(long actorUserId, long fileId) throws Exception {
        long owner = findOwnerIdByFileId(fileId);
        if (owner > 0 && owner == actorUserId) return true;
        Perms p = getPermissions(actorUserId, fileId);
        return p != null && p.canRead;
    }

    /** True if actor is the owner OR has can_write share. */
    public static boolean hasWriteAccess(long actorUserId, long fileId) throws Exception {
        long owner = findOwnerIdByFileId(fileId);
        if (owner > 0 && owner == actorUserId) return true;
        Perms p = getPermissions(actorUserId, fileId);
        return p != null && p.canWrite;
    }

    // ---------------------------------------------------------------------
    // JSON lists (string builders to match your style)
    // ---------------------------------------------------------------------

    /** Files shared with this user. */
    public static String listSharedWithUserJson(long userId) throws Exception {
        String sql = """
            SELECT f.id AS file_id,
                   f.filename,
                   f.owner_id,
                   u.email AS owner_email,
                   f.size_bytes,
                   f.updated_at,
                   s.can_read,
                   s.can_write
            FROM shares s
            JOIN files f ON f.id = s.file_id
            JOIN users u ON u.id = f.owner_id
            WHERE s.shared_with_user_id = ?
            ORDER BY f.updated_at DESC, f.id DESC
        """;
        StringBuilder sb = new StringBuilder(2048);
        sb.append("[");
        boolean first = true;
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!first) sb.append(",");
                    first = false;
                    long fileId     = rs.getLong("file_id");
                    String name     = rs.getString("filename");
                    long ownerId    = rs.getLong("owner_id");
                    String ownerEm  = rs.getString("owner_email");
                    long sizeBytes  = rs.getLong("size_bytes");
                    Timestamp up    = rs.getTimestamp("updated_at");
                    boolean cr      = rs.getBoolean("can_read");
                    boolean cw      = rs.getBoolean("can_write");

                    sb.append("{")
                      .append("\"id\":").append(fileId).append(",")
                      .append("\"filename\":\"").append(esc(name)).append("\",")
                      .append("\"ownerId\":").append(ownerId).append(",")
                      .append("\"ownerEmail\":\"").append(esc(ownerEm)).append("\",")
                      .append("\"sizeBytes\":").append(sizeBytes).append(",")
                      .append("\"updatedAt\":\"").append(up == null ? "" : esc(up.toInstant().toString())).append("\",")
                      .append("\"canRead\":").append(cr).append(",")
                      .append("\"canWrite\":").append(cw)
                      .append("}");
                }
            }
        }
        sb.append("]");
        return sb.toString();
    }

    /** All shares for files owned by ownerId. */
    public static String listSharesForOwnerJson(long ownerId) throws Exception {
        String sql = """
            SELECT s.file_id, f.filename,
                   s.shared_with_user_id, u.email AS shared_email,
                   s.can_read, s.can_write, s.created_at
            FROM shares s
            JOIN files f ON f.id = s.file_id
            JOIN users u ON u.id = s.shared_with_user_id
            WHERE f.owner_id = ?
            ORDER BY s.created_at DESC, s.file_id DESC
        """;
        StringBuilder sb = new StringBuilder(2048);
        sb.append("[");
        boolean first = true;
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, ownerId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!first) sb.append(",");
                    first = false;
                    long fileId     = rs.getLong("file_id");
                    String name     = rs.getString("filename");
                    long targetId   = rs.getLong("shared_with_user_id");
                    String email    = rs.getString("shared_email");
                    boolean cr      = rs.getBoolean("can_read");
                    boolean cw      = rs.getBoolean("can_write");
                    Timestamp ct    = rs.getTimestamp("created_at");

                    sb.append("{")
                      .append("\"fileId\":").append(fileId).append(",")
                      .append("\"filename\":\"").append(esc(name)).append("\",")
                      .append("\"sharedWithUserId\":").append(targetId).append(",")
                      .append("\"sharedWithEmail\":\"").append(esc(email)).append("\",")
                      .append("\"canRead\":").append(cr).append(",")
                      .append("\"canWrite\":").append(cw).append(",")
                      .append("\"createdAt\":\"").append(ct == null ? "" : esc(ct.toInstant().toString())).append("\"")
                      .append("}");
                }
            }
        }
        sb.append("]");
        return sb.toString();
    }

    private static String esc(String s) { return (s == null) ? "" : s.replace("\\","\\\\").replace("\"","\\\""); }
}