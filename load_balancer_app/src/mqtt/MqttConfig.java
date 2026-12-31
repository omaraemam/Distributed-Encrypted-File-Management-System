// NO package (default package for the Load Balancer)

public class MqttConfig {

    // ---------- Broker ----------
    public static final String BROKER_HOST = getenvOrDefault("MQTT_BROKER", "mqtt-broker");
    public static final int    BROKER_PORT = parseIntOrDefault(System.getenv("MQTT_PORT"), 1883);

    // ---------- GUI <-> LB topics (GUI publishes to these; LB subscribes) ----------
    // These are here for consistency (your MainServer currently inlines them).
    public static final String GUI_FILES_REQUEST  = "gui/files/request";   // CREATE | DELETE
    public static final String GUI_FILES_RESPONSE = "gui/files/response";  // unified responses
    public static final String GUI_FILES_EXPORT   = "gui/files/export";    // EXPORT
    public static final String GUI_FILES_READ     = "gui/files/read";      // READ
    public static final String GUI_FILES_WRITE    = "gui/files/write";     // WRITE / WRITE_CHUNK

    // ---------- LB -> FP topics (LB publishes; FP subscribes) ----------
    // Pulled from environment to match docker-compose.yml. Safe defaults included.
    public static final String LB_FILES_CREATE   = getenvOrDefault("LB_FILES_CREATE",   "lb/files/create");
    public static final String LB_FILES_READ     = getenvOrDefault("LB_FILES_READ",     "lb/files/read");
    public static final String LB_FILES_WRITE    = getenvOrDefault("LB_FILES_WRITE",    "lb/files/write");
    public static final String LB_FILES_EXPORT   = getenvOrDefault("LB_FILES_EXPORT",   "lb/files/export");
    public static final String LB_FILES_DELETE   = getenvOrDefault("LB_FILES_DELETE",   "lb/files/delete");
    public static final String LB_FILES_RESPONSE = getenvOrDefault("LB_FILES_RESPONSE", "lb/files/response");

    // ---------- Helpers ----------
    private static String getenvOrDefault(String key, String def) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? def : v;
    }
    private static int parseIntOrDefault(String v, int def) {
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v.trim()); } catch (Exception ignore) { return def; }
    }
}