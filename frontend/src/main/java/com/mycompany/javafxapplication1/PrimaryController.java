package com.mycompany.javafxapplication1;

import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.stage.Stage;


import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.prefs.Preferences;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Login screen controller.
 * - POST /auth/login
 * - Saves session to SQLite (token/email/role)
 * - Runs lightweight sync (validate token + admin users cache)
 *
 * Now also boots an MQTT client and provides a "Test Create" publisher
 * to send a CREATE request to the Load Balancer and receive an ACK with fileId.
 */
public class PrimaryController {

    @FXML private Button registerBtn;
    @FXML private Button loginBtn;           // make sure your FXML has fx:id="loginBtn"
    @FXML private TextField userTextField;   // email
    @FXML private PasswordField passPasswordField;

    private final HttpClient http = HttpClient.newHttpClient();

    // If GUI runs inside Docker network: "http://load-balancer:1234"
    // If GUI runs on host: set env var API_BASE="http://localhost:1234"
    private static final String BASE =
            System.getenv().getOrDefault("API_BASE", "http://load-balancer:1234");

    // -----------------------------
    // MQTT wiring (GUI side)
    // -----------------------------
    private static final String MQTT_HOST =
            System.getenv().getOrDefault("MQTT_BROKER", "mqtt-broker");
    private static final int MQTT_PORT =
            Integer.parseInt(System.getenv().getOrDefault("MQTT_PORT", "1883"));

    private static final String REQ_TOPIC = "gui/files/request";
    private static final String RESP_TOPIC = "gui/files/response";

    // Reuse a single GUI MQTT client across this controller lifecycle
    private GuiMqttClient guiMqtt;

    /** Optional HTTP ping to check LB reachability */
    @FXML
    public void onButtonClick() {
        String url = BASE + "/ping";
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .GET()
                .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenAccept(res -> {
                    System.out.println("GUI → LB status: " + res.statusCode());
                    System.out.println("GUI → LB body: " + res.body()); // expect "pong"
                })
                .exceptionally(ex -> {
                    System.err.println("GUI → LB error: " + ex.getMessage());
                    return null;
                });
    }

    /** Navigate to register.fxml */
    @FXML
    private void registerBtnHandler(ActionEvent event) {
        try {
            Stage stage = (Stage) registerBtn.getScene().getWindow();
            FXMLLoader loader = new FXMLLoader(getClass().getResource("register.fxml"));
            Parent root = loader.load();
            Scene scene = new Scene(root, 640, 480);
            stage.setScene(scene);
            stage.setTitle("Register a new User");
            stage.show();
        } catch (Exception e) {
            e.printStackTrace();
            dialogue("Load error", "Could not open register screen.");
        }
    }

    /**
     * LOGIN flow:
     * 1) POST /auth/login with {email,password}
     * 2) Parse {token,id,displayName,role}
     * 3) Save session to SQLite (token,email,role)
     * 4) Run SyncManager: startupSync() + syncUsersCacheIfAdmin()
     * 5) Go to secondary.fxml with SessionContext
     */
    @FXML
    private void switchToSecondary() {
        String email = userTextField.getText().trim();
        String pass  = passPasswordField.getText();

        if (email.isBlank() || pass.isBlank()) {
            dialogue("Missing info", "Please enter both email and password.");
            return;
        }

        // Simple JSON body (no external libs)
        String json = "{\"email\":\"" + escapeJson(email) + "\",\"password\":\"" + escapeJson(pass) + "\"}";

        if (loginBtn != null) loginBtn.setDisable(true);

        HttpRequest loginReq = HttpRequest.newBuilder()
                .uri(URI.create(BASE + "/auth/login"))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();

        http.sendAsync(loginReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenAccept(loginResp -> {
                    if (loginResp.statusCode() >= 200 && loginResp.statusCode() < 300) {
                        try {
                            String body = loginResp.body();

                            String token = extractToken(body);
                            if (token == null || token.isBlank()) {
                                Platform.runLater(() ->
                                        dialogue("Login error", "Server did not return a token.\nResponse:\n" + body));
                                return;
                            }

                            long uid   = extractOptionalId(body, -1L);
                            String name = extractOptionalDisplayName(body, email);
                            String role = extractOptionalRole(body, "user");

                            // Save session
                            SessionStore.saveToken(token);

                            try {
                                DB local = new DB();
                                local.saveSession("token", token);
                                local.saveSession("email", email);
                                local.saveSession("role", role);

                                SyncManager sm = new SyncManager(local, BASE);
                                sm.startupSync();
                                sm.syncUsersCacheIfAdmin();
                            } catch (Exception ex) {
                                ex.printStackTrace();
                            }

                            SessionContext session = new SessionContext(uid, token, name, BASE, role);

                            Platform.runLater(() ->
                                    goToSecondaryScene(session, new String[]{email, pass}));

                        } catch (Exception parseEx) {
                            Platform.runLater(() ->
                                    dialogue("Login error", "Could not parse login response.\n" + loginResp.body()));
                        }
                    } else {
                        Platform.runLater(() ->
                                dialogue("Login failed (HTTP " + loginResp.statusCode() + ")", loginResp.body()));
                    }
                })
                .exceptionally(ex -> {
                    Platform.runLater(() -> dialogue("Network error", ex.getMessage()));
                    return null;
                })
                .whenComplete((v, t) -> {
                    if (loginBtn != null) {
                        Platform.runLater(() -> loginBtn.setDisable(false));
                    }
                });
    }

    /** Load secondary.fxml, pass SessionContext and your credentials */
    private void goToSecondaryScene(SessionContext session, String[] credentials) {
        try {
            Stage stage = (Stage) registerBtn.getScene().getWindow();

            FXMLLoader loader = new FXMLLoader(getClass().getResource("secondary.fxml"));
            Parent root = loader.load();

            SecondaryController controller = loader.getController();
            controller.initSession(session);
            controller.initialise(credentials);

            Scene scene = new Scene(root, 640, 480);
            stage.setScene(scene);
            stage.setTitle("Show Users");
            stage.show();
        } catch (Exception e) {
            e.printStackTrace();
            dialogue("Navigation error", "Could not open next screen.");
        }
    }

    // --------- MQTT Test Create Publisher ---------

    /**
     * Optional: wire this to a temporary test button in your login screen FXML,
     * e.g. onAction="#onTestCreateClick".
     *
     * Sends a CREATE request over MQTT to the LB and prints the ACK/NACK (with fileId) in the console.
     *
     * NOTE: ownerId is set to 1L for testing. Change it to a valid users.id in your MySQL.
     */
    @FXML
    public void onTestCreateClick() {
        try {
            ensureMqttConnected();

            long ownerId = 1L; // TODO: replace with a valid users.id from MySQL

            String correlationId = "gui-test-" + UUID.randomUUID();

            // Build request payload
            CreateReq req = new CreateReq();
            req.action = "CREATE";
            req.ownerId = ownerId;
            req.user = "omar@example.com"; // shown in LB logs only
            req.fileName = "demo.txt";
            req.mimeType = "text/plain";
            req.replyTo = RESP_TOPIC;
            req.correlationId = correlationId;

            String json = JsonUtil.toJson(req);

            guiMqtt.publishJson(REQ_TOPIC, json);
            System.out.println("[GUI] → Published CREATE | corr=" + correlationId);

            // ACK is handled in the subscriber set up in ensureMqttConnected()

        } catch (Exception ex) {
            ex.printStackTrace();
            dialogue("MQTT error", ex.getMessage());
        }
    }

    // --------- Helpers ---------

    private static String extractToken(String json) {
        Matcher m = Pattern.compile("\"token\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (m.find()) return m.group(1);
        throw new RuntimeException("token not found");
    }

    private static long extractOptionalId(String json, long defVal) {
        Matcher m = Pattern.compile("\"id\"\\s*:\\s*(\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : defVal;
    }

    private static String extractOptionalDisplayName(String json, String fallback) {
        Matcher m = Pattern.compile("\"displayName\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        if (m.find()) return m.group(1);

        Matcher m2 = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m2.find() ? m2.group(1) : fallback;
    }

    private static String extractOptionalRole(String json, String def) {
        Matcher m = Pattern.compile("\"role\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        if (!m.find()) return def;

        String v = m.group(1).trim().toLowerCase();
        return (v.equals("admin") || v.equals("user")) ? v : def;
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    /** Simple dialogue helper */
    private void dialogue(String headerMsg, String contentMsg) {
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle("Message");
        alert.setHeaderText(headerMsg);
        alert.setContentText(contentMsg);
        alert.showAndWait();
    }

    /** Persist the token */
    public static class SessionStore {
        private static final Preferences prefs =
                Preferences.userRoot().node("comp20081/cloudapp");

        public static void saveToken(String token) { prefs.put("session_token", token); }

        public static String loadToken() { return prefs.get("session_token", null); }

        public static void clear() { prefs.remove("session_token"); }
    }

    /** On load, try to read local SQLite and validate token. Also boot MQTT subscriber. */
    public void initialize() {
        try {
            DB local = new DB();
            String token = local.loadSession("token");
            String email = local.loadSession("email");
            String role  = local.loadSession("role");

            if (token != null && !token.isBlank()) {
                System.out.println("Loaded local SQLite session:");
                System.out.println("  email=" + email);
                System.out.println("  role=" + role);

                try {
                    SyncManager sm = new SyncManager(local, BASE);
                    sm.startupSync();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }

            // Boot MQTT (connect + subscribe to responses)
            ensureMqttConnected();

        } catch (Exception ex) {
            ex.printStackTrace();
        }
    }

    // -----------------------------
    // MQTT bootstrap + subscriber
    // -----------------------------

    private void ensureMqttConnected() throws Exception {
        if (guiMqtt == null) {
            guiMqtt = new GuiMqttClient(MQTT_HOST, MQTT_PORT);
        }
        if (!guiMqtt.isConnected()) {
            guiMqtt.connect();
        }

        // Subscribe once to responses; replace handler if re-called
        guiMqtt.subscribe(RESP_TOPIC, (topic, msg) -> {
            String body = new String(msg.getPayload(), StandardCharsets.UTF_8);
            System.out.println("[GUI] ← ACK/NACK: " + body);

            try {
                MqttFileResponse resp = JsonUtil.fromJson(body, MqttFileResponse.class);
                if (resp != null) {
                    Platform.runLater(() -> {
                        if ("QUEUED".equalsIgnoreCase(resp.status)) {
                            System.out.println("[GUI] Created fileId = " + resp.fileId + " (QUEUED)");
                        } else if ("ERROR".equalsIgnoreCase(resp.status)) {
                            dialogue("Create failed", resp.message != null ? resp.message : "Unknown error");
                        } else {
                            System.out.println("[GUI] Status: " + resp.status);
                        }
                    });
                }
            } catch (Exception ex) {
                ex.printStackTrace();
            }
        });
    }

    // -----------------------------
    // DTOs for GUI-side JSON build
    // -----------------------------

    /** Minimal CREATE request payload used by onTestCreateClick(). */
    static class CreateReq {
        public String correlationId;
        public String action;        // "CREATE"
        public Long ownerId;         // required
        public String user;          // just for logs
        public String fileName;      // required
        public String mimeType;      // optional
        public String replyTo;       // required
    }

    /** Mirror of LB response with fileId added. */
    static class MqttFileResponse {
        public String correlationId;
        public String jobId;
        public String status;   // QUEUED / COMPLETED / FAILED / ERROR
        public String message;
        public Long fileId;     // present for CREATE_ACK
    }
}