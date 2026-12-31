package com.mycompany.javafxapplication1;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.event.ActionEvent;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.stage.Modality;
import javafx.stage.Stage;
// NEW: WebView for HTML metrics dashboard
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;

import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;

public class SecondaryController {

    @FXML private TextField userTextField;
    @FXML private TableView<FilesItem> dataTableView;  // now shows Files
    @FXML private Button secondaryButton;
    @FXML private Button refreshBtn;
    @FXML private TextField customTextField;
    @FXML private Button adminButton;   // admin-only button
    @FXML private Button healthBtn;     // storage health button
    @FXML private Button metricsBtn;    // NEW: performance metrics (admin-only)

    // Session passed from PrimaryController
    private SessionContext session;

    // HTTP + JSON
    private final HttpClient http = HttpClient.newHttpClient();
    private final Gson gson = new Gson();
    private final ObservableList<FilesItem> files = FXCollections.observableArrayList();

    /** Receive the authenticated session — PrimaryController calls this first
     * @param session */
    public void initSession(SessionContext session) {
        this.session = session;

        // Admin-only controls: bind managed->visible so they don't take space when hidden
        boolean isAdmin = (session != null && session.isAdmin());
        if (adminButton != null) {
            adminButton.managedProperty().bind(adminButton.visibleProperty());
            adminButton.setVisible(isAdmin);
        }
        if (healthBtn != null) {
            // If you want health only for admins, keep these two lines; otherwise remove them.
            healthBtn.managedProperty().bind(healthBtn.visibleProperty());
            healthBtn.setVisible(isAdmin);
        }
        if (metricsBtn != null) {
            metricsBtn.managedProperty().bind(metricsBtn.visibleProperty());
            metricsBtn.setVisible(isAdmin);
        }

        // Build files table columns once
        if (dataTableView.getColumns().isEmpty()) {
            TableColumn<FilesItem, Long> idCol = new TableColumn<>("ID");
            idCol.setPrefWidth(70);
            idCol.setCellValueFactory(new PropertyValueFactory<>("id"));

            TableColumn<FilesItem, String> nameCol = new TableColumn<>("Filename");
            nameCol.setPrefWidth(180);
            nameCol.setCellValueFactory(new PropertyValueFactory<>("filename"));

            TableColumn<FilesItem, Long> sizeCol = new TableColumn<>("Size (bytes)");
            sizeCol.setPrefWidth(120);
            sizeCol.setCellValueFactory(new PropertyValueFactory<>("sizeBytes"));

            TableColumn<FilesItem, String> typeCol = new TableColumn<>("MIME");
            typeCol.setPrefWidth(160);
            typeCol.setCellValueFactory(new PropertyValueFactory<>("contentType"));

            TableColumn<FilesItem, String> updatedCol = new TableColumn<>("Updated");
            updatedCol.setPrefWidth(180);
            updatedCol.setCellValueFactory(new PropertyValueFactory<>("updatedAt"));

            dataTableView.getColumns().addAll(idCol, nameCol, sizeCol, typeCol, updatedCol);
            dataTableView.setItems(files);
        }

        // Load my files immediately
        loadFiles();
    }

    /** PrimaryController calls this second — show display name instead of login/email */
    public void initialise(String[] credentials) {
        String fallbackEmail = (credentials != null && credentials.length > 0) ? credentials[0] : "";
        String nameToShow = (session != null && session.displayName() != null && !session.displayName().isBlank())
                ? session.displayName()
                : fallbackEmail;

        // Show the user's display name in the field
        userTextField.setText(nameToShow);

        // Make it read-only to avoid confusion (we're just displaying identity here)
        userTextField.setEditable(false);
        userTextField.setFocusTraversable(false);
        userTextField.setStyle("-fx-opacity: 1;"); // keep text fully visible when non-editable

        // Refresh files
        loadFiles();
    }

    @FXML
    private void RefreshBtnHandler(ActionEvent event){
        // keep your custom field behaviour
        Stage primaryStage = (Stage) customTextField.getScene().getWindow();
        Object data = primaryStage.getUserData();
        if (data != null) {
            customTextField.setText(data.toString());
        }
        // and refresh files list
        loadFiles();
    }

    private void loadFiles() {
        try {
            if (session == null || session.userId() <= 0 || session.token() == null || session.token().isBlank()) {
                files.setAll(List.of());
                return;
            }

            String url = session.baseUrl() + "/api/files?ownerId=" + session.userId();
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + session.token())
                    .GET()
                    .build();

            http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenAccept(res -> {
                    if (res.statusCode() >= 200 && res.statusCode() < 300) {
                        String body = res.body();
                        try {
                            Type listType = new TypeToken<List<FilesItem>>(){}.getType();
                            List<FilesItem> parsed = gson.fromJson(body, listType);
                            parsed.forEach(FilesItem::normalizeDates);
                            Platform.runLater(() -> files.setAll(parsed));
                        } catch (Exception parseEx) {
                            parseEx.printStackTrace();
                            Platform.runLater(() -> files.setAll(List.of()));
                        }
                    } else {
                        System.err.println("Files API HTTP " + res.statusCode() + ": " + res.body());
                        Platform.runLater(() -> files.setAll(List.of()));
                    }
                })
                .exceptionally(ex -> {
                    ex.printStackTrace();
                    Platform.runLater(() -> files.setAll(List.of()));
                    return null;
                });

        } catch (Exception e) {
            e.printStackTrace();
            files.setAll(List.of());
        }
    }

    // ===== Your existing buttons/flows preserved =====

    @FXML
    private void OpenCommandLineGUI() {
        try {
            Parent root = FXMLLoader.load(
                getClass().getResource("/com/mycompany/javafxapplication1/CommandLineGUI.fxml")
            );
            Stage stage = new Stage();
            stage.setTitle("Command Line GUI");
            stage.setScene(new Scene(root));
            stage.show();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @FXML
    private void openFileManager() {
        try {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("FileManager.fxml"));
            Parent root = loader.load();

            FileManagerController controller = loader.getController();
            controller.initSession(session); // pass current session

            Stage stage = new Stage();
            stage.setTitle("File Manager");
            stage.setScene(new Scene(root, 600, 480));
            stage.show();
        } catch (Exception e) {
            e.printStackTrace();
            Alert a = new Alert(Alert.AlertType.ERROR, e.getMessage());
            a.setHeaderText("Error opening File Manager");
            a.showAndWait();
        }
    }

    @FXML
    private void switchToPrimary(){
        Stage secondaryStage = new Stage();
        Stage primaryStage = (Stage) secondaryButton.getScene().getWindow();
        try {
            FXMLLoader loader = new FXMLLoader();
            loader.setLocation(getClass().getResource("primary.fxml"));
            Parent root = loader.load();
            Scene scene = new Scene(root, 640, 480);
            secondaryStage.setScene(scene);
            secondaryStage.setTitle("Login");
            secondaryStage.show();
            primaryStage.close();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /** Open Profile Settings and pass the same session */
    @FXML
    public void openProfileSettings(ActionEvent event) {
        try {
            if (session == null || session.token() == null || session.token().isBlank()) {
                new Alert(Alert.AlertType.WARNING, "No session found. Please login again.").showAndWait();
                return;
            }

            FXMLLoader loader = new FXMLLoader(
                getClass().getResource("/com/mycompany/javafxapplication1/ProfileSettings.fxml")
            );
            Parent root = loader.load();

            ProfileSettingsController ctrl = loader.getController();
            ctrl.init(session);

            Stage stage = new Stage();
            stage.setTitle("Profile Settings");
            stage.initModality(Modality.APPLICATION_MODAL);
            stage.setResizable(false);
            stage.setScene(new Scene(root));
            stage.showAndWait();

        } catch (Exception ex) {
            ex.printStackTrace();
        }
    }

    /** Admin-only button handler */
    @FXML
    private void onAdminManageUsers(ActionEvent event) {
        if (session == null || !session.isAdmin()) {
            new Alert(Alert.AlertType.ERROR, "You are not authorized for admin actions.").showAndWait();
            return;
        }
        try {
            FXMLLoader loader = new FXMLLoader(
                getClass().getResource("/com/mycompany/javafxapplication1/Admin.fxml")
            );
            Parent root = loader.load();

            AdminController ctrl = loader.getController();
            ctrl.init(session);

            Stage stage = new Stage();
            stage.setTitle("Admin · Users");
            stage.setScene(new Scene(root));
            stage.setResizable(true);
            stage.show();
        } catch (Exception ex) {
            ex.printStackTrace();
            new Alert(Alert.AlertType.ERROR, "Failed to open Admin view:\n" + ex.getMessage()).showAndWait();
        }
    }

    // ================= Model mapping LB JSON =================

    public static class FilesItem {
        private long id;
        private String publicId;
        private long ownerId;
        private String filename;
        private String contentType;
        private long sizeBytes;
        private String storagePath;
        private String partitionId;
        private String checksumSha256;
        private boolean isDeleted;
        private String createdAt; // ISO string
        private String updatedAt; // ISO string

        // getters for PropertyValueFactory
        public long getId() { return id; }
        public String getPublicId() { return publicId; }
        public long getOwnerId() { return ownerId; }
        public String getFilename() { return filename; }
        public String getContentType() { return contentType; }
        public long getSizeBytes() { return sizeBytes; }
        public String getStoragePath() { return storagePath; }
        public String getPartitionId() { return partitionId; }
        public String getChecksumSha256() { return checksumSha256; }
        public boolean isDeleted() { return isDeleted; }
        public String getCreatedAt() { return createdAt; }
        public String getUpdatedAt() { return updatedAt; }

        public void normalizeDates() {
            this.createdAt = shortenIso(createdAt);
            this.updatedAt = shortenIso(updatedAt);
        }
        private static String shortenIso(String iso) {
            if (iso == null || iso.isBlank()) return "";
            try {
                OffsetDateTime odt = OffsetDateTime.parse(iso);
                String s = odt.toString();
                int t = s.indexOf('T');
                if (t > 0) {
                    String date = s.substring(0, t);
                    String time = s.substring(t + 1);
                    if (time.length() >= 5) time = time.substring(0, 5);
                    time = time.replace("Z", "");
                    return date + " " + time;
                }
                return iso;
            } catch (DateTimeParseException e) {
                return iso;
            }
        }
    }

    // ===================== Storage health check (existing) =====================

    /** Lightweight POJOs to parse /admin/health response */
    private static final class HealthResponse {
        List<HealthNode> nodes;
    }
    private static final class HealthNode {
        String id;
        String status;       // "UP" | "DOWN" | "UNKNOWN"
        boolean healthy;     // boolean derived by LB (fresh + not backoff)
        long lastSeenMs;
        long ageMs;
        int  failureCount;
        long backoffUntilMs;
    }

    /** Button handler to check storage container health and show a small dialog. */
    @FXML
    private void onCheckStorageHealth(ActionEvent event) {
        try {
            if (session == null || session.baseUrl() == null || session.baseUrl().isBlank()) {
                new Alert(Alert.AlertType.WARNING, "No active session/base URL. Please login again.").showAndWait();
                return;
            }

            String url = session.baseUrl() + "/admin/health";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .GET() // endpoint may be public; change if you want auth
                    .build();

            http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenAccept(res -> {
                    if (res.statusCode() >= 200 && res.statusCode() < 300) {
                        try {
                            HealthResponse hr = gson.fromJson(res.body(), HealthResponse.class);
                            Platform.runLater(() -> showHealthDialog(hr));
                        } catch (Exception parseEx) {
                            Platform.runLater(() ->
                                    new Alert(Alert.AlertType.ERROR, "Failed to parse /admin/health").showAndWait()
                            );
                        }
                    } else {
                        Platform.runLater(() ->
                                new Alert(Alert.AlertType.ERROR,
                                        "Health endpoint HTTP " + res.statusCode() + ":\n" + res.body()).showAndWait()
                        );
                    }
                })
                .exceptionally(ex -> {
                    Platform.runLater(() ->
                            new Alert(Alert.AlertType.ERROR, "Health check failed:\n" + ex.getMessage()).showAndWait()
                    );
                    return null;
                });

        } catch (Exception e) {
            new Alert(Alert.AlertType.ERROR, "Health check error:\n" + e.getMessage()).showAndWait();
        }
    }

    private void showHealthDialog(HealthResponse hr) {
        StringBuilder sb = new StringBuilder();
        if (hr == null || hr.nodes == null || hr.nodes.isEmpty()) {
            sb.append("No nodes reported. Check CHUNK_NODES on the Load Balancer.");
        } else {
            for (HealthNode n : hr.nodes) {
                String icon;
                if ("UP".equalsIgnoreCase(n.status) && n.healthy) icon = "✅";
                else if ("DOWN".equalsIgnoreCase(n.status) || !n.healthy) icon = "❌";
                else icon = "⚪";
                String age = (n.ageMs >= 0) ? (Math.round(n.ageMs / 100.0) / 10.0) + "s" : "n/a";
                sb.append(icon).append("  ")
                  .append(n.id == null ? "?" : n.id)
                  .append("  (").append(n.status == null ? "UNKNOWN" : n.status).append(")")
                  .append("  age=").append(age)
                  .append("  fail=").append(n.failureCount)
                  .append('\n');
            }
        }

        Alert a = new Alert(Alert.AlertType.INFORMATION);
        a.setTitle("Storage Health");
        a.setHeaderText("Storage containers");
        a.setContentText(sb.toString());
        a.getDialogPane().setMinWidth(420);
        a.showAndWait();
    }

    // ===================== NEW: Performance Metrics (Admin-only) =====================

    @FXML
    private void onShowMetrics(ActionEvent event) {
        if (session == null || !session.isAdmin()) {
            new Alert(Alert.AlertType.ERROR, "You are not authorized to view metrics.").showAndWait();
            return;
        }
        if (session.baseUrl() == null || session.baseUrl().isBlank()) {
            new Alert(Alert.AlertType.WARNING, "No active session/base URL. Please login again.").showAndWait();
            return;
        }

        final String url = session.baseUrl() + "/api/metrics?format=html";

        // If you configured a METRICS_SECRET on the LB, we can pass it as a header here.
        String secret = System.getenv("METRICS_SECRET"); // optional (works if GUI runs in same env)
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "text/html");
        if (secret != null && !secret.isBlank()) {
            b.header("X-Metrics-Secret", secret.trim());
        }
        HttpRequest req = b.GET().build();

        // Quick “fetching” info
        Alert fetching = new Alert(Alert.AlertType.INFORMATION, "Fetching metrics dashboard…");
        fetching.setHeaderText("Performance Metrics");
        fetching.getDialogPane().setMinWidth(380);
        fetching.show();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(res -> Platform.runLater(() -> {
                fetching.close();
                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    String html = res.body();
                    try {
                        showMetricsHtmlInWebView(html);
                    } catch (NoClassDefFoundError | Exception webErr) {
                        // Fallback if javafx-web not present
                        TextArea ta = new TextArea(html);
                        ta.setEditable(false);
                        ta.setWrapText(true);
                        ta.setPrefRowCount(22);
                        ta.setPrefColumnCount(80);
                        Dialog<Void> dlg = new Dialog<>();
                        dlg.setTitle("Load Balancer · Performance Metrics");
                        dlg.getDialogPane().setContent(ta);
                        dlg.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
                        dlg.getDialogPane().setMinWidth(720);
                        dlg.getDialogPane().setMinHeight(520);
                        dlg.showAndWait();
                    }
                } else {
                    new Alert(Alert.AlertType.ERROR,
                            "Metrics HTTP " + res.statusCode() + ":\n" + res.body()).showAndWait();
                }
            }))
            .exceptionally(ex -> {
                Platform.runLater(fetching::close);
                Platform.runLater(() ->
                        new Alert(Alert.AlertType.ERROR, "Metrics error:\n" + ex.getMessage()).showAndWait()
                );
                return null;
            });
    }

    /** Render the HTML dashboard in a WebView (requires javafx-web). */
    private void showMetricsHtmlInWebView(String html) {
        WebView webView = new WebView();
        WebEngine engine = webView.getEngine();
        engine.loadContent(html, "text/html");

        Stage stage = new Stage();
        stage.setTitle("Load Balancer · Performance Metrics");
        stage.setScene(new Scene(webView, 900, 700));
        stage.show();
    }
}