package com.mycompany.javafxapplication1;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.sql.*;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.Arrays;
import java.util.Random;
import java.util.Scanner;
import java.util.logging.Level;
import java.util.logging.Logger;

import javafx.collections.FXCollections;
import javafx.collections.ObservableList;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * GUI-local SQLite utility.
 * - Keeps your original demo Users table (name, password)
 * - Adds local tables for sessions, temp files, users_cache, meta
 * - Adds files_cache + shares_cache (with robust transaction handling)
 *
 * NOTE: Local DB is a cache only. Remote MySQL remains authoritative.
 */
public class DB {
    private static final Logger LOG = Logger.getLogger(DB.class.getName());

    // Single SQLite file next to the GUI app:
    private final String url = "jdbc:sqlite:comp20081.db";

    // The original demo table names you already used
    private final String dataBaseTableName = "Users";
    private final int timeoutSeconds = 30;

    // Password hashing, as in your original code
    private final Random random = new SecureRandom();
    private final String characters = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private final int iterations = 10000;
    private final int keylength = 256;
    private String saltValue;

    // Per-thread transaction connection
    private static final ThreadLocal<Connection> TX = new ThreadLocal<>();

    public DB() {
        // Load or create salt
        try {
            File fp = new File(".salt");
            if (!fp.exists()) {
                saltValue = getSaltvalue(30);
                try (FileWriter w = new FileWriter(fp)) {
                    w.write(saltValue);
                }
            } else {
                try (Scanner sc = new Scanner(fp, StandardCharsets.UTF_8)) {
                    while (sc.hasNextLine()) {
                        saltValue = sc.nextLine();
                    }
                }
            }
        } catch (IOException e) {
            e.printStackTrace();
        }

        // Ensure all required local tables exist
        try {
            initLocalTables();
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Failed to initialize local SQLite tables", e);
        }
    }

    // --------------------------------------------------------------------
    // SQLite schema (local-only)
    // --------------------------------------------------------------------
    private void initLocalTables() throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        try (Connection conn = DriverManager.getConnection(url);
             Statement st = conn.createStatement()) {
            st.setQueryTimeout(timeoutSeconds);

            // Your original demo table
            st.executeUpdate("CREATE TABLE IF NOT EXISTS " + dataBaseTableName + " (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "name TEXT," +
                    "password TEXT" +
                    ")");

            // Local session key/value store (token, email, role, baseUrl, etc.)
            st.executeUpdate("CREATE TABLE IF NOT EXISTS sessions (" +
                    "key TEXT PRIMARY KEY, " +
                    "value TEXT" +
                    ")");

            // Temp files table (as you had)
            st.executeUpdate("CREATE TABLE IF NOT EXISTS temp_files (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "path TEXT, " +
                    "created_at TEXT DEFAULT CURRENT_TIMESTAMP" +
                    ")");

            // Cache of remote MySQL users for Admin UI (kept)
            st.executeUpdate("CREATE TABLE IF NOT EXISTS users_cache (" +
                    "id INTEGER PRIMARY KEY, " +
                    "email TEXT NOT NULL UNIQUE, " +
                    "role TEXT NOT NULL, " +
                    "updated_at INTEGER NOT NULL" +
                    ")");

            // Meta key-value (e.g., last sync timestamp)
            st.executeUpdate("CREATE TABLE IF NOT EXISTS meta (" +
                    "key TEXT PRIMARY KEY, " +
                    "value TEXT" +
                    ")");

            // ======================= SYNC CACHES =======================

            // files_cache -> mirrors GET /api/files?ownerId=<me>
            // 'deleted' lets us keep a tombstone when not seen in a refresh.
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS files_cache (
                  id           INTEGER PRIMARY KEY,   -- fileId
                  owner_id     INTEGER NOT NULL,
                  filename     TEXT    NOT NULL,
                  size_bytes   INTEGER,
                  updated_at   TEXT,
                  last_seen_at TEXT,
                  deleted      INTEGER NOT NULL DEFAULT 0
                )
            """);

            // shares_cache -> mirrors GET /api/shared-with-me
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS shares_cache (
                  file_id      INTEGER PRIMARY KEY,
                  filename     TEXT    NOT NULL,
                  owner_id     INTEGER NOT NULL,
                  owner_email  TEXT,
                  size_bytes   INTEGER,
                  updated_at   TEXT,
                  can_read     INTEGER NOT NULL DEFAULT 0,
                  can_write    INTEGER NOT NULL DEFAULT 0,
                  last_seen_at TEXT
                )
            """);
        }
    }

    // --------------------------------------------------------------------
    // Original demo helpers (intentionally preserved)
    // --------------------------------------------------------------------

    /** Create demo table (kept for compatibility) */
    public void createTable(String tableName) throws ClassNotFoundException {
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection connection = DriverManager.getConnection(url);
                 Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(timeoutSeconds);
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + tableName +
                        "(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, password TEXT)");
            }
        } catch (SQLException ex) {
            LOG.log(Level.SEVERE, null, ex);
        }
    }

    /** Drop a table (demo) */
    public void delTable(String tableName) throws ClassNotFoundException {
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection connection = DriverManager.getConnection(url);
                 Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(timeoutSeconds);
                statement.executeUpdate("DROP TABLE IF EXISTS " + tableName);
            }
        } catch (SQLException ex) {
            LOG.log(Level.SEVERE, null, ex);
        }
    }

    /** Insert a demo user into local Users table (unrelated to MySQL auth) */
    public void addDataToDB(String user, String password) throws InvalidKeySpecException, ClassNotFoundException {
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection connection = DriverManager.getConnection(url);
                 PreparedStatement ps = connection.prepareStatement(
                         "INSERT INTO " + dataBaseTableName + " (name, password) VALUES(?, ?)")
            ) {
                ps.setString(1, user);
                ps.setString(2, generateSecurePassword(password));
                ps.executeUpdate();
            }
        } catch (SQLException ex) {
            LOG.log(Level.SEVERE, null, ex);
        }
    }

    /** Load rows from your local demo Users table */
    public ObservableList<User> getDataFromTable() throws ClassNotFoundException {
        ObservableList<User> result = FXCollections.observableArrayList();
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection connection = DriverManager.getConnection(url);
                 Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(timeoutSeconds);
                try (ResultSet rs = statement.executeQuery("SELECT * FROM " + this.dataBaseTableName)) {
                    while (rs.next()) {
                        result.add(new User(rs.getString("name"), rs.getString("password")));
                    }
                }
            }
        } catch (SQLException ex) {
            LOG.log(Level.SEVERE, null, ex);
        }
        return result;
    }

    /** Validate against the local demo Users table */
    public boolean validateUser(String user, String pass) throws InvalidKeySpecException, ClassNotFoundException {
        boolean ok = false;
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection connection = DriverManager.getConnection(url);
                 Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(timeoutSeconds);
                String inPass = generateSecurePassword(pass);
                try (ResultSet rs = statement.executeQuery("SELECT name, password FROM " + this.dataBaseTableName)) {
                    while (rs.next()) {
                        if (user.equals(rs.getString("name")) && rs.getString("password").equals(inPass)) {
                            ok = true;
                            break;
                        }
                    }
                }
            }
        } catch (SQLException ex) {
            LOG.log(Level.SEVERE, null, ex);
        }
        return ok;
    }

    // --------------------------------------------------------------------
    // NEW: local sessions + sync helpers
    // --------------------------------------------------------------------

    /** Save a session key (e.g., token/email/role/baseUrl) */
    public void saveSession(String key, String value) throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        String sql =
            "INSERT INTO sessions(key, value) VALUES(?, ?) " +
            "ON CONFLICT(key) DO UPDATE SET value = excluded.value";
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    /** Load a session key (returns null if missing) */
    public String loadSession(String key) throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement ps = connection.prepareStatement("SELECT value FROM sessions WHERE key=?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getString(1);
            }
        }
        return null;
    }

    /** Delete a session key */
    public void deleteSession(String key) throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement ps = connection.prepareStatement("DELETE FROM sessions WHERE key=?")) {
            ps.setString(1, key);
            ps.executeUpdate();
        }
    }

    /** Record a local temporary file path (e.g., chosen upload path) */
    public void saveTempFilePath(String path) throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement ps = connection.prepareStatement("INSERT INTO temp_files(path) VALUES(?)")) {
            ps.setString(1, path);
            ps.executeUpdate();
        }
    }

    /** (Optional) List recent temp file paths */
    public ObservableList<String> listTempFiles(int limit) throws ClassNotFoundException, SQLException {
        ObservableList<String> out = FXCollections.observableArrayList();
        Class.forName("org.sqlite.JDBC");
        String sql = "SELECT path FROM temp_files ORDER BY id DESC LIMIT ?";
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    // ---- meta helpers (for last sync timestamps, etc.) ----

    public void setMeta(String key, String value) throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        String sql = "INSERT INTO meta(key,value) VALUES(?,?) " +
                     "ON CONFLICT(key) DO UPDATE SET value=excluded.value";
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    public String getMeta(String key) throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        String sql = "SELECT value FROM meta WHERE key = ?";
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getString(1);
            }
        }
        return null;
    }

    // ---- users_cache helpers for Admin UI ----

    public void truncateUsersCache() throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection(url);
             Statement st = connection.createStatement()) {
            st.executeUpdate("DELETE FROM users_cache");
        }
    }

    public void upsertUsersCache(int id, String email, String role, long updatedAt)
            throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        String sql = """
            INSERT INTO users_cache(id, email, role, updated_at)
            VALUES(?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
              email=excluded.email,
              role=excluded.role,
              updated_at=excluded.updated_at
        """;
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, id);
            ps.setString(2, email);
            ps.setString(3, role);
            ps.setLong(4, updatedAt);
            ps.executeUpdate();
        }
    }

    /** Read cached users for binding to TableView (id, email, role, updated_at). */
    public ObservableList<String[]> listCachedUsers() throws ClassNotFoundException, SQLException {
        ObservableList<String[]> rows = FXCollections.observableArrayList();
        Class.forName("org.sqlite.JDBC");
        String sql = "SELECT id, email, role, updated_at FROM users_cache ORDER BY email";
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new String[]{
                    Integer.toString(rs.getInt("id")),
                    rs.getString("email"),
                    rs.getString("role"),
                    Long.toString(rs.getLong("updated_at"))
                });
            }
        }
        return rows;
    }

    // --------------------------------------------------------------------
    // Transaction helpers (TX-aware)
    // --------------------------------------------------------------------

    /** Begin a transaction on the current thread. */
    public void beginTx() throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        // If a previous TX connection exists and is closed, discard it.
        Connection prev = TX.get();
        if (prev != null) {
            try { if (!prev.isClosed()) prev.close(); } catch (Exception ignore) {}
            TX.remove();
        }
        Connection c = DriverManager.getConnection(url);
        c.setAutoCommit(false);
        TX.set(c);
    }

    /** Commit the current thread's transaction (and close its connection). */
    public void commitTx() throws SQLException {
        Connection c = TX.get();
        if (c != null) {
            try {
                c.commit();
                c.setAutoCommit(true);
            } finally {
                try { c.close(); } catch (Exception ignore) {}
                TX.remove();
            }
        }
    }

    /** Rollback, close, and clear TX on this thread (quiet). */
    public void rollbackTxQuiet() {
        try {
            Connection c = TX.get();
            if (c != null) {
                try {
                    c.rollback();
                    c.setAutoCommit(true);
                } finally {
                    try { c.close(); } catch (Exception ignore) {}
                    TX.remove();
                }
            }
        } catch (Exception ignored) {}
    }

    // ---------- Internal helpers to avoid closing TX connections ----------

    /** Return the active TX connection if present and open; otherwise open a new standalone connection. */
    private Connection txOrNew() throws SQLException {
        Connection c = TX.get();
        if (c != null) {
            if (c.isClosed()) {
                // Recreate a TX connection if somehow closed mid-flight
                c = DriverManager.getConnection(url);
                try { c.setAutoCommit(false); } catch (SQLException ignore) {}
                TX.set(c);
            }
            return c; // TX connection must NOT be closed by caller
        }
        // Standalone, caller should close
        return DriverManager.getConnection(url);
    }

    /** Close only if this call used a standalone (non-TX) connection. */
    private void closeIfStandalone(Connection c) {
        if (TX.get() == null && c != null) {
            try { c.close(); } catch (Exception ignore) {}
        }
    }

    // ====================================================================
    // ===================  SYNC CACHE HELPERS  ============================
    // ====================================================================

    /** ISO-8601 UTC timestamp, e.g., 2026-02-14T07:35:22Z */
    private static String nowIsoUtc() {
        return java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).toString();
    }

    // --------------- FILES CACHE (My Files) ---------------

    /** Upsert a single file row into the local cache, tagging a syncSeenIso. */
    public void upsertFilesCache(long id, long ownerId, String filename, Long sizeBytes, String updatedAtIso, String syncSeenIso)
            throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        String sql = """
            INSERT INTO files_cache(id, owner_id, filename, size_bytes, updated_at, last_seen_at, deleted)
            VALUES(?, ?, ?, ?, ?, ?, 0)
            ON CONFLICT(id) DO UPDATE SET
              owner_id     = excluded.owner_id,
              filename     = excluded.filename,
              size_bytes   = excluded.size_bytes,
              updated_at   = excluded.updated_at,
              last_seen_at = excluded.last_seen_at,
              deleted      = 0
        """;

        Connection c = txOrNew();
        boolean standalone = (TX.get() == null);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.setLong(2, ownerId);
            ps.setString(3, filename != null ? filename : "");
            if (sizeBytes == null) ps.setNull(4, Types.BIGINT); else ps.setLong(4, sizeBytes);
            ps.setString(5, updatedAtIso != null ? updatedAtIso : "");
            ps.setString(6, syncSeenIso != null ? syncSeenIso : nowIsoUtc());
            ps.executeUpdate();
        } finally {
            closeIfStandalone(c);
        }
    }

    /** Mark as deleted any file rows not seen in the given sync pass. */
    public void finalizeFilesCache(String syncSeenIso) throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        String sql = "UPDATE files_cache SET deleted=1 WHERE last_seen_at IS NULL OR last_seen_at < ?";

        Connection c = txOrNew();
        boolean standalone = (TX.get() == null);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, syncSeenIso);
            ps.executeUpdate();
        } finally {
            closeIfStandalone(c);
        }
        // keep a marker in meta (standalone connection is fine here)
        setMeta("files_cache_last_sync", syncSeenIso);
    }

    /** Optional: list non-deleted files for the UI (id, filename, size_bytes, updated_at). */
    public ObservableList<String[]> listFilesCacheForUi() throws ClassNotFoundException, SQLException {
        ObservableList<String[]> rows = FXCollections.observableArrayList();
        Class.forName("org.sqlite.JDBC");
        String sql = """
            SELECT id, filename, size_bytes, updated_at
            FROM files_cache
            WHERE deleted=0
            ORDER BY updated_at DESC, id DESC
        """;
        try (Connection c = DriverManager.getConnection(url);
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new String[]{
                        Long.toString(rs.getLong("id")),
                        rs.getString("filename"),
                        Long.toString(rs.getLong("size_bytes")),
                        rs.getString("updated_at")
                });
            }
        }
        return rows;
    }

    // --------------- SHARES CACHE (Shared with Me) ---------------

    /** Upsert a single shared-with-me row into the local cache, tagging a syncSeenIso. */
    public void upsertSharesCache(long fileId, String filename, long ownerId, String ownerEmail,
                                  Long sizeBytes, String updatedAtIso, boolean canRead, boolean canWrite,
                                  String syncSeenIso)
            throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        String sql = """
            INSERT INTO shares_cache(file_id, filename, owner_id, owner_email, size_bytes, updated_at, can_read, can_write, last_seen_at)
            VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(file_id) DO UPDATE SET
              filename     = excluded.filename,
              owner_id     = excluded.owner_id,
              owner_email  = excluded.owner_email,
              size_bytes   = excluded.size_bytes,
              updated_at   = excluded.updated_at,
              can_read     = excluded.can_read,
              can_write    = excluded.can_write,
              last_seen_at = excluded.last_seen_at
        """;

        Connection c = txOrNew();
        boolean standalone = (TX.get() == null);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, fileId);
            ps.setString(2, filename != null ? filename : "");
            ps.setLong(3, ownerId);
            ps.setString(4, ownerEmail != null ? ownerEmail : "");
            if (sizeBytes == null) ps.setNull(5, Types.BIGINT); else ps.setLong(5, sizeBytes);
            ps.setString(6, updatedAtIso != null ? updatedAtIso : "");
            ps.setInt(7, canRead ? 1 : 0);
            ps.setInt(8, canWrite ? 1 : 0);
            ps.setString(9, syncSeenIso != null ? syncSeenIso : nowIsoUtc());
            ps.executeUpdate();
        } finally {
            closeIfStandalone(c);
        }
    }

    /** Remove share rows not seen in the given sync pass. */
    public void finalizeSharesCache(String syncSeenIso) throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        String sql = "DELETE FROM shares_cache WHERE last_seen_at IS NULL OR last_seen_at < ?";

        Connection c = txOrNew();
        boolean standalone = (TX.get() == null);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, syncSeenIso);
            ps.executeUpdate();
        } finally {
            closeIfStandalone(c);
        }
        setMeta("shares_cache_last_sync", syncSeenIso);
    }

    /** Optional: list shares for the UI (file_id, filename, owner_email, can_read, can_write, updated_at). */
    public ObservableList<String[]> listSharesCacheForUi() throws ClassNotFoundException, SQLException {
        ObservableList<String[]> rows = FXCollections.observableArrayList();
        Class.forName("org.sqlite.JDBC");
        String sql = """
            SELECT file_id, filename, owner_email, can_read, can_write, updated_at
            FROM shares_cache
            ORDER BY updated_at DESC, file_id DESC
        """;
        try (Connection c = DriverManager.getConnection(url);
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new String[]{
                        Long.toString(rs.getLong("file_id")),
                        rs.getString("filename"),
                        rs.getString("owner_email"),
                        Integer.toString(rs.getInt("can_read")),
                        Integer.toString(rs.getInt("can_write")),
                        rs.getString("updated_at")
                });
            }
        }
        return rows;
    }

    // --------------- SYNC CYCLE UTILS ---------------

    /** Start a sync cycle: returns the iso timestamp to tag rows seen in this pass. */
    public String startSyncCycleIso() {
        return nowIsoUtc();
    }

    // --------------------------------------------------------------------
    // Hashing utilities (as in your original)
    // --------------------------------------------------------------------
    private String getSaltvalue(int length) {
        StringBuilder finalval = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            finalval.append(characters.charAt(random.nextInt(characters.length())));
        }
        return finalval.toString();
    }

    private byte[] hash(char[] password, byte[] salt) throws InvalidKeySpecException {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, keylength);
        Arrays.fill(password, Character.MIN_VALUE);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
            return skf.generateSecret(spec).getEncoded();
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            throw new AssertionError("Error while hashing a password: " + e.getMessage(), e);
        } finally {
            spec.clearPassword();
        }
    }

    public String generateSecurePassword(String password) throws InvalidKeySpecException {
        byte[] securePassword = hash(password.toCharArray(), saltValue.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(securePassword);
    }

    // --------------------------------------------------------------------
    // Misc
    // --------------------------------------------------------------------
    public String getTableName() { return this.dataBaseTableName; }

    public void log(String message) { System.out.println(message); }
}
