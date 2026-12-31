// src/db/FileDao.java
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

public class FileDao {

    // ---------- Existing helpers ----------
    public boolean userExists(long ownerId) throws Exception {
        String sql = "SELECT 1 FROM users WHERE id = ? LIMIT 1";
        try (Connection conn = Db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, ownerId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    // ---------- duplicates by (ownerId, filename) ----------
    // (With hard delete, this will be false after the row is removed)
    public boolean existsByOwnerAndFilename(long ownerId, String filename) throws Exception {
        String sql = "SELECT 1 FROM files WHERE owner_id = ? AND filename = ? LIMIT 1";
        try (Connection conn = Db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, ownerId);
            ps.setString(2, filename);
            try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        }
    }

    /** Inserts and returns files.id (numeric PK). Enforces uniqueness per owner via DB index. */
    public long createFile(long ownerId, String fileName, String contentType) throws Exception {
        if (contentType == null || contentType.isBlank()) contentType = "application/octet-stream";

        String sql = "INSERT INTO files (public_id, owner_id, filename, content_type, size_bytes) " +
                     "VALUES (UUID(), ?, ?, ?, 0)";
        try (Connection conn = Db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, ownerId);
            ps.setString(2, fileName);
            ps.setString(3, contentType);
            int updated = ps.executeUpdate();
            if (updated != 1) throw new IllegalStateException("Failed to insert file row");
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) return keys.getLong(1);
            }
            throw new IllegalStateException("No generated key returned for files.id");
        } catch (SQLException ex) {
            // Friendly message if DB unique index blocks duplicates (SQLState 23000)
            if ("23000".equals(ex.getSQLState())) {
                throw new IllegalStateException("A file with that name already exists for this user.", ex);
            }
            throw ex;
        }
    }

    // ---------- update size + updated_at (called after Save) ----------
    public void updateSizeAndUpdatedAt(long id, long sizeBytes) throws Exception {
        String sql = "UPDATE files SET size_bytes = ?, updated_at = NOW() WHERE id = ?";
        try (Connection conn = Db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, sizeBytes);
            ps.setLong(2, id);
            ps.executeUpdate();
        }
    }

    // ---------- findById ----------
    public FileRow findById(long id) throws Exception {
        String sql = """
            SELECT id, public_id, owner_id, filename, content_type, size_bytes, storage_path,
                   partition_id, checksum_sha256, created_at, updated_at
            FROM files
            WHERE id = ?
            LIMIT 1
        """;
        try (Connection conn = Db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return mapRow(rs);
            }
        }
        return null;
    }

    // ---------- getByIdAndOwner (used by DELETE) ----------
    public FileRow getByIdAndOwner(long fileId, long ownerId) throws Exception {
        String sql = """
            SELECT id, public_id, owner_id, filename, content_type, size_bytes, storage_path,
                   partition_id, checksum_sha256, created_at, updated_at
            FROM files
            WHERE id = ? AND owner_id = ?
            LIMIT 1
        """;
        try (Connection conn = Db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, fileId);
            ps.setLong(2, ownerId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return mapRow(rs);
            }
        }
        return null;
    }

    // ---------- HARD DELETE ----------
    public boolean deleteByIdAndOwner(long fileId, long ownerId) throws Exception {
        String sql = "DELETE FROM files WHERE id = ? AND owner_id = ? LIMIT 1";
        try (Connection conn = Db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, fileId);
            ps.setLong(2, ownerId);
            int n = ps.executeUpdate();
            return n > 0;
        }
    }

    // ---------- Rows + listByOwner + JSON ----------
    public static class FileRow {
        public long id;
        public String publicId;   // CHAR(36)
        public long ownerId;
        public String filename;
        public String contentType;
        public long sizeBytes;
        public String storagePath;    // may be NULL
        public String partitionId;    // may be NULL
        public String checksumSha256; // may be NULL
        public Timestamp createdAt;
        public Timestamp updatedAt;
    }

    /** Returns all current files for an owner, latest first */
    public List<FileRow> listByOwner(long ownerId) throws Exception {
        String sql = """
            SELECT id, public_id, owner_id, filename, content_type, size_bytes, storage_path,
                   partition_id, checksum_sha256, created_at, updated_at
            FROM files
            WHERE owner_id = ?
            ORDER BY id DESC
        """;
        List<FileRow> rows = new ArrayList<>();
        try (Connection conn = Db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, ownerId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(mapRow(rs));
            }
        }
        return rows;
    }

    public static String filesToJson(List<FileRow> rows) {
        StringBuilder sb = new StringBuilder(Math.max(1024, rows.size() * 200));
        sb.append("[");
        boolean first = true;
        for (FileRow r : rows) {
            if (!first) sb.append(",");
            first = false;
            String created = (r.createdAt == null) ? "" : r.createdAt.toInstant().toString();
            String updated = (r.updatedAt == null) ? "" : r.updatedAt.toInstant().toString();
            sb.append("{")
              .append("\"id\":").append(r.id).append(",")
              .append("\"publicId\":\"").append(esc(r.publicId)).append("\",")
              .append("\"ownerId\":").append(r.ownerId).append(",")
              .append("\"filename\":\"").append(esc(r.filename)).append("\",")
              .append("\"contentType\":\"").append(esc(r.contentType)).append("\",")
              .append("\"sizeBytes\":").append(r.sizeBytes).append(",")
              .append("\"storagePath\":").append(r.storagePath == null ? "null" : "\"" + esc(r.storagePath) + "\"").append(",")
              .append("\"partitionId\":").append(r.partitionId == null ? "null" : "\"" + esc(r.partitionId) + "\"").append(",")
              .append("\"checksumSha256\":").append(r.checksumSha256 == null ? "null" : "\"" + esc(r.checksumSha256) + "\"").append(",")
              .append("\"createdAt\":\"").append(esc(created)).append("\",")
              .append("\"updatedAt\":\"").append(esc(updated)).append("\"")
              .append("}");
        }
        sb.append("]");
        return sb.toString();
    }

    // single row -> JSON (used by /api/files/{id})
    public static String fileToJson(FileRow r) {
        String created = (r.createdAt == null) ? "" : r.createdAt.toInstant().toString();
        String updated = (r.updatedAt == null) ? "" : r.updatedAt.toInstant().toString();
        return new StringBuilder(512)
            .append("{")
            .append("\"id\":").append(r.id).append(",")
            .append("\"publicId\":\"").append(esc(r.publicId)).append("\",")
            .append("\"ownerId\":").append(r.ownerId).append(",")
            .append("\"filename\":\"").append(esc(r.filename)).append("\",")
            .append("\"contentType\":\"").append(esc(r.contentType)).append("\",")
            .append("\"sizeBytes\":").append(r.sizeBytes).append(",")
            .append("\"storagePath\":").append(r.storagePath == null ? "null" : "\"" + esc(r.storagePath) + "\"").append(",")
            .append("\"partitionId\":").append(r.partitionId == null ? "null" : "\"" + esc(r.partitionId) + "\"").append(",")
            .append("\"checksumSha256\":").append(r.checksumSha256 == null ? "null" : "\"" + esc(r.checksumSha256) + "\"").append(",")
            .append("\"createdAt\":\"").append(esc(created)).append("\",")
            .append("\"updatedAt\":\"").append(esc(updated)).append("\"")
            .append("}")
            .toString();
    }

    // ---------- utils ----------
    private static FileRow mapRow(ResultSet rs) throws Exception {
        FileRow r = new FileRow();
        r.id = rs.getLong("id");
        r.publicId = rs.getString("public_id");
        r.ownerId = rs.getLong("owner_id");
        r.filename = rs.getString("filename");
        r.contentType = rs.getString("content_type");
        r.sizeBytes = safeLong(rs, "size_bytes");
        r.storagePath = rs.getString("storage_path");
        r.partitionId = rs.getString("partition_id");
        r.checksumSha256 = rs.getString("checksum_sha256");
        r.createdAt = rs.getTimestamp("created_at");
        r.updatedAt = rs.getTimestamp("updated_at");
        return r;
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
    private static long safeLong(ResultSet rs, String col) {
        try { long v = rs.getLong(col); return rs.wasNull() ? 0L : v; } catch (Exception e) { return 0L; }
    }

}