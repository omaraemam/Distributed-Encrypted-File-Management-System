package com.mycompany.javafxapplication1;

import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.value.ChangeListener;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.util.Duration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;

/** Controller for the Audit Log window. */
public class AuditLogController {

    // ---- Table & columns ----
    @FXML private TableView<AuditLogItem> table;
    @FXML private TableColumn<AuditLogItem, String> tsCol;
    @FXML private TableColumn<AuditLogItem, String> actorCol;
    @FXML private TableColumn<AuditLogItem, String> actionCol;
    @FXML private TableColumn<AuditLogItem, String> targetCol;
    @FXML private TableColumn<AuditLogItem, Boolean> successCol;
    @FXML private TableColumn<AuditLogItem, String> ipCol;
    @FXML private TableColumn<AuditLogItem, String> detailsCol;

    // ---- Controls ----
    @FXML private TextField limitField;
    @FXML private CheckBox autoRefreshCheck;
    @FXML private TextField intervalField;
    @FXML private Label status;

    private SessionContext session;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(6)) // disambiguate Duration
            .build();

    // Auto-refresh state
    private Timeline autoTl;
    private volatile boolean inFlight = false;
    private ChangeListener<Boolean> showingListener;

    /** Called by AdminController after loading the FXML to pass the session. */
    public void initWithSession(SessionContext session) {
        this.session = session;
        setupColumns();
        hookWindowLifecycle();
        onRefresh(); // initial load
    }

    private void setupColumns() {
        // Lambda-based factories (no reflection / modules hassle)
        tsCol.setCellValueFactory(cd -> new SimpleStringProperty(cd.getValue().getTs()));
        actorCol.setCellValueFactory(cd -> new SimpleStringProperty(nz(cd.getValue().getActorEmail())));
        actionCol.setCellValueFactory(cd -> new SimpleStringProperty(nz(cd.getValue().getAction())));
        targetCol.setCellValueFactory(cd -> new SimpleStringProperty(nz(cd.getValue().getTargetEmail())));
        successCol.setCellValueFactory(cd -> new SimpleBooleanProperty(cd.getValue().isSuccess()).asObject());
        ipCol.setCellValueFactory(cd -> new SimpleStringProperty(nz(cd.getValue().getIp())));
        detailsCol.setCellValueFactory(cd -> new SimpleStringProperty(nz(cd.getValue().getDetails())));

        // Optional: nicer icon for success
        successCol.setCellFactory(col -> new TableCell<>() {
            @Override protected void updateItem(Boolean v, boolean empty) {
                super.updateItem(v, empty);
                setText(empty || v == null ? "" : (v ? "✔" : "✖"));
                setStyle("-fx-alignment: CENTER;");
            }
        });

        table.setPlaceholder(new Label("No audit events to show"));
    }

    private void hookWindowLifecycle() {
        // Start/stop auto refresh with window visibility and checkbox
        Platform.runLater(() -> {
            var window = table.getScene().getWindow();
            showingListener = (obs, wasShowing, isShowing) -> {
                if (isShowing) {
                    if (autoRefreshCheck.isSelected()) startAutoRefresh();
                } else {
                    stopAutoRefresh();
                }
            };
            window.showingProperty().addListener(showingListener);

            autoRefreshCheck.selectedProperty().addListener((obs, was, is) -> {
                if (is) startAutoRefresh(); else stopAutoRefresh();
            });
        });
    }

    private void startAutoRefresh() {
        stopAutoRefresh(); // rebuild with new interval
        int seconds = 5;
        try {
            seconds = Math.max(2, Math.min(300, Integer.parseInt(intervalField.getText().trim())));
        } catch (Exception ignore) {
            intervalField.setText("5");
            seconds = 5;
        }
        autoTl = new Timeline(new KeyFrame(Duration.seconds(seconds), e -> {
            if (!inFlight) onRefresh();
        }));
        autoTl.setCycleCount(Timeline.INDEFINITE);
        autoTl.play();
        setStatus("Auto refresh every " + seconds + "s");
    }

    private void stopAutoRefresh() {
        if (autoTl != null) {
            autoTl.stop();
            autoTl = null;
        }
    }

    @FXML
    private void onClose() {
        stopAutoRefresh();
        if (showingListener != null && table.getScene() != null) {
            var window = table.getScene().getWindow();
            if (window != null) window.showingProperty().removeListener(showingListener);
            showingListener = null;
        }
        table.getScene().getWindow().hide();
    }

    @FXML
    private void onRefresh() {
        if (session == null) return;
        if (inFlight) return; // don’t overlap requests
        inFlight = true;

        int limit = 200;
        try { limit = Integer.parseInt(limitField.getText().trim()); } catch (Exception ignore) {}

        String url = session.baseUrl() + "/admin/logs?limit=" + limit;

        setStatus("Loading logs...");
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Authorization", "Bearer " + session.token())
                .timeout(java.time.Duration.ofSeconds(8)) // disambiguate Duration
                .GET()
                .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenAccept(resp -> {
                    if (resp.statusCode() == 200) {
                        List<AuditLogItem> rows = parseJson(resp.body());
                        Platform.runLater(() -> {
                            table.getItems().setAll(rows);
                            setStatus("Loaded " + rows.size() + " events" + (autoTl != null ? " · auto" : ""));
                        });
                    } else {
                        Platform.runLater(() -> {
                            alert(Alert.AlertType.ERROR,
                                    "Fetch failed (HTTP " + resp.statusCode() + ")",
                                    resp.body());
                            setStatus("Failed");
                        });
                    }
                })
                .exceptionally(ex -> {
                    ex.printStackTrace();
                    Platform.runLater(() -> setStatus("Network error: " + ex.getMessage()));
                    return null;
                })
                .whenComplete((a, b) -> inFlight = false);
    }

    private void setStatus(String s) { status.setText(s); }

    private void alert(Alert.AlertType t, String h, String m) {
        Alert a = new Alert(t);
        a.setHeaderText(h); a.setContentText(m); a.showAndWait();
    }

    private static String nz(String s) { return s == null ? "" : s; }

    // ---------------------------
    // Minimal JSON parsing (keep)
    // ---------------------------
    private List<AuditLogItem> parseJson(String json) {
        // Expected JSON: [{"id":1,"ts":"2026-01-27T21:50:00Z","actorEmail":"a@b.com","action":"DELETE_USER", ...}, ...]
        List<AuditLogItem> list = new ArrayList<>();
        try {
            String s = json == null ? "" : json.trim();
            if (s.isEmpty() || s.equals("[]")) return list;

            if (s.startsWith("[")) s = s.substring(1);
            if (s.endsWith("]")) s = s.substring(0, s.length() - 1);
            if (s.isBlank()) return list;

            String[] objs = s.split("\\},\\s*\\{"); // naive but fine for our flat JSON
            for (String o : objs) {
                String obj = o.trim();
                if (!obj.startsWith("{")) obj = "{" + obj;
                if (!obj.endsWith("}")) obj = obj + "}";

                AuditLogItem it = new AuditLogItem();
                it.setId(getLong(obj, "\"id\":"));
                it.setTs(getString(obj, "\"ts\":"));
                it.setActorUserId(getLong(obj, "\"actorUserId\":"));
                it.setActorEmail(getString(obj, "\"actorEmail\":"));
                it.setAction(getString(obj, "\"action\":"));
                it.setTargetUserId(getLongNullable(obj, "\"targetUserId\":"));
                it.setTargetEmail(getString(obj, "\"targetEmail\":"));
                it.setSuccess(getBoolean(obj, "\"success\":"));
                it.setIp(getString(obj, "\"ip\":"));
                it.setDetails(getString(obj, "\"details\":"));
                list.add(it);
            }
        } catch (Exception ex) {
            ex.printStackTrace();
        }
        return list;
    }

    private static String getString(String obj, String key) {
        int i = obj.indexOf(key);
        if (i < 0) return "";
        i = obj.indexOf('"', i + key.length());
        int j = obj.indexOf('"', i + 1);
        return (i >= 0 && j > i) ? obj.substring(i + 1, j) : "";
    }
    private static long getLong(String obj, String key) {
        int i = obj.indexOf(key);
        if (i < 0) return 0;
        i += key.length();
        int j = i;
        while (j < obj.length() && "-0123456789".indexOf(obj.charAt(j)) >= 0) j++;
        return Long.parseLong(obj.substring(i, j));
    }
    private static Long getLongNullable(String obj, String key) {
        int i = obj.indexOf(key);
        if (i < 0) return null;
        i += key.length();
        int j = i;
        while (j < obj.length() && "-0123456789".indexOf(obj.charAt(j)) >= 0) j++;
        if (j == i) return null;
        return Long.parseLong(obj.substring(i, j));
    }
    private static boolean getBoolean(String obj, String key) {
        int i = obj.indexOf(key);
        if (i < 0) return false;
        i += key.length();
        String tail = obj.substring(i).trim().toLowerCase();
        return tail.startsWith("true");
    }

    // ---------------------------------
    // Row model (public static is safe)
    // ---------------------------------
    public static class AuditLogItem {
        private long id;
        private String ts;            // ISO-8601 string from server
        private long actorUserId;
        private String actorEmail;
        private String action;        // e.g., LOGIN_SUCCESS, CREATE_USER, DELETE_USER, ROLE_CHANGE
        private Long targetUserId;
        private String targetEmail;
        private boolean success;
        private String ip;
        private String details;

        public long getId() { return id; }
        public String getTs() { return ts; }
        public long getActorUserId() { return actorUserId; }
        public String getActorEmail() { return actorEmail; }
        public String getAction() { return action; }
        public Long getTargetUserId() { return targetUserId; }
        public String getTargetEmail() { return targetEmail; }
        public boolean isSuccess() { return success; }
        public String getIp() { return ip; }
        public String getDetails() { return details; }

        public void setId(long id) { this.id = id; }
        public void setTs(String ts) { this.ts = ts; }
        public void setActorUserId(long actorUserId) { this.actorUserId = actorUserId; }
        public void setActorEmail(String actorEmail) { this.actorEmail = actorEmail; }
        public void setAction(String action) { this.action = action; }
        public void setTargetUserId(Long targetUserId) { this.targetUserId = targetUserId; }
        public void setTargetEmail(String targetEmail) { this.targetEmail = targetEmail; }
        public void setSuccess(boolean success) { this.success = success; }
        public void setIp(String ip) { this.ip = ip; }
        public void setDetails(String details) { this.details = details; }
    }
}