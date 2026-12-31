// MqttConfig.java
// Centralized MQTT topics + storage paths + node identity for FP/LB/GUI.
// Reads from environment with safe defaults to match docker-compose.yml.

public final class MqttConfig {

    // ---------- Broker ----------
    public static final String BROKER_HOST = envOr("MQTT_BROKER", "mqtt-broker");
    public static final int    BROKER_PORT = parseIntOrDefault(System.getenv("MQTT_PORT"), 1883);

    // ---------- GUI <-> LB (GUI publishes; LB subscribes) ----------
    public static final String GUI_FILES_REQUEST  = "gui/files/request";   // CREATE | DELETE
    public static final String GUI_FILES_RESPONSE = "gui/files/response";  // unified responses (LB/FP -> GUI)
    public static final String GUI_FILES_EXPORT   = "gui/files/export";    // EXPORT
    public static final String GUI_FILES_READ     = "gui/files/read";      // READ
    public static final String GUI_FILES_WRITE    = "gui/files/write";     // WRITE / WRITE_CHUNK

    // ---------- LB -> FP (LB publishes; FP subscribes) ----------
    public static final String LB_FILES_CREATE   = envOr("LB_FILES_CREATE",   "lb/files/create");
    public static final String LB_FILES_READ     = envOr("LB_FILES_READ",     "lb/files/read");
    public static final String LB_FILES_WRITE    = envOr("LB_FILES_WRITE",    "lb/files/write");  // WRITE & WRITE_CHUNK
    public static final String LB_FILES_EXPORT   = envOr("LB_FILES_EXPORT",   "lb/files/export");
    public static final String LB_FILES_DELETE   = envOr("LB_FILES_DELETE",   "lb/files/delete");
    public static final String LB_FILES_RESPONSE = envOr("LB_FILES_RESPONSE", "lb/files/response");

    // ---------- Storage paths (used by PartitionerWorker) ----------
    // Compose sets:
    //   PARTITION_BASE: /data/files
    //   EXPORT_DIR:     /export
    public static final String BASE_DIR   = envOr("PARTITION_BASE", "/data/files");
    public static final String EXPORT_DIR = envOr("EXPORT_DIR",     "/export");

    // ---------- Chunking knobs ----------
    // Compose sets on FP/storage nodes:
    //   CHUNK_SIZE: "1048576"
    //   STUB_SIZE_BYTES: "0"
    public static final int  CHUNK_SIZE = parseIntOrDefault(System.getenv("CHUNK_SIZE"), 1048576);
    public static final long STUB_SIZE  = parseLongOrDefault(System.getenv("STUB_SIZE_BYTES"), 0L);

    // ---------- Node identity / mode (needed by App.java) ----------
    // Compose sets:
    //   PARTITION_MODE: single
    //   NODE_ID: "c1" (or "c2", "c3")
    public static final String MODE    = envOr("PARTITION_MODE", "single");
    public static final String NODE_ID = envOr("NODE_ID", "");

    private MqttConfig() {}

    // ---------- Helpers ----------
    private static String envOr(String key, String def) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? def : v.trim();
    }
    private static int parseIntOrDefault(String v, int def) {
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v.trim()); } catch (Exception ignore) { return def; }
    }
    private static long parseLongOrDefault(String v, long def) {
        if (v == null || v.isBlank()) return def;
        try { return Long.parseLong(v.trim()); } catch (Exception ignore) { return def; }
    }
}