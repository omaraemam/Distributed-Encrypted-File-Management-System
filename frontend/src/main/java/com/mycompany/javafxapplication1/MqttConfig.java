package com.mycompany.javafxapplication1;

public class MqttConfig {

    public static final String BROKER_HOST = getenvOrDefault("MQTT_BROKER", "mqtt-broker");
    public static final int BROKER_PORT = Integer.parseInt(getenvOrDefault("MQTT_PORT", "1883"));

    // PING
    public static final String GUI_PING = "gui/ping";
    public static final String GUI_PING_RESPONSE = "gui/ping/response";

    // FILE JOB TOPICS
    public static final String GUI_FILES_REQUEST  = "gui/files/request";   // CREATE
    public static final String GUI_FILES_RESPONSE = "gui/files/response";  // unified responses
    public static final String GUI_FILES_EXPORT   = "gui/files/export";    // EXPORT (Download)
    public static final String GUI_FILES_READ     = "gui/files/read";      // NEW: READ
    public static final String GUI_FILES_WRITE    = "gui/files/write";     // NEW: WRITE

    private static String getenvOrDefault(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? def : v;
    }
}