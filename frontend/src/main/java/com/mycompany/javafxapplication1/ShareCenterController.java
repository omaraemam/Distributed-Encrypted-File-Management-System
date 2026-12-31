package com.mycompany.javafxapplication1;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.scene.control.cell.PropertyValueFactory;
import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.MqttMessage;

import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

public class ShareCenterController {

    // ----- Header / Tabs -----
    @FXML private Label headerUserLabel;
    @FXML private TabPane tabs;

    // ----- Shared With Me tab -----
    @FXML private TableView<SharedItem> sharedWithMeTable;
    @FXML private TableColumn<SharedItem, Long>   colSwmId;
    @FXML private TableColumn<SharedItem, String> colSwmFilename;
    @FXML private TableColumn<SharedItem, String> colSwmOwner;
    @FXML private TableColumn<SharedItem, Boolean> colSwmCanRead;
    @FXML private TableColumn<SharedItem, Boolean> colSwmCanWrite;
    @FXML private TableColumn<SharedItem, String> colSwmUpdated;
    @FXML private TextArea sharedContentArea;

    @FXML private Button btnOpenShared;
    @FXML private Button btnDownloadShared;
    @FXML private Button btnSaveShared;

    @FXML private Label statusShared;
    @FXML private TextArea logShared;

    // ----- Manage Shares tab -----
    @FXML private TableView<OwnedFile> ownedFilesTable;
    @FXML private TableColumn<OwnedFile, Long>   colOwnId;
    @FXML private TableColumn<OwnedFile, String> colOwnName;
    @FXML private TableColumn<OwnedFile, Long>   colOwnSize;
    @FXML private TableColumn<OwnedFile, String> colOwnUpdated;

    @FXML private Label selectedOwnedFileLabel;

    @FXML private TableView<ShareRow> currentSharesTable;
    @FXML private TableColumn<ShareRow, Long>    colShareUserId;
    @FXML private TableColumn<ShareRow, String>  colShareEmail;
    @FXML private TableColumn<ShareRow, Boolean> colShareRead;
    @FXML private TableColumn<ShareRow, Boolean> colShareWrite;
    @FXML private TableColumn<ShareRow, String>  colShareCreated;

    @FXML private TextField targetUserIdField;

    @FXML private CheckBox chkRead;
    @FXML private CheckBox chkWrite;

    @FXML private Label statusOwned;
    @FXML private TextArea logOwned;

    // ----- Session / HTTP / MQTT -----
    private SessionContext session;
    private final HttpClient http = HttpClient.newHttpClient();
    private final Gson gson = new Gson();

    private GuiMqttClient mqtt;
    // correlationId -> handler (consumes full response)
    private final Map<String, Consumer<FileManagerController.MqttFileResponse>> pendingByCorr =
            Collections.synchronizedMap(new HashMap<>());

    // Local SQLite cache
    private final DB db = new DB();
    /** GUI-side artificial delay helper (30–90s), same as FileManagerController. */
    private static long guiDelayMs() {
        long min = 30_000L, max = 90_000L;
        return min + java.util.concurrent.ThreadLocalRandom.current().nextLong(max - min + 1);
    }


    // Base URL
    private static final String LB_BASE_URL = "http://load-balancer:1234";

    // ===== Lifecycle =====
    public void init(SessionContext session) {
        this.session = session;
        headerUserLabel.setText("Signed in as: " + session.displayName() + "  (id=" + session.userId() + ")");
        setupTables();
        Platform.runLater(() -> {
            try {
                refreshSharedWithMe();
                refreshOwnedFiles();
            } catch (Exception e) { appendOwned("init error: " + e.getMessage()); }
        });
    }

    private void setupTables() {
        // SWM table
        colSwmId.setCellValueFactory(new PropertyValueFactory<>("id"));
        colSwmFilename.setCellValueFactory(new PropertyValueFactory<>("filename"));
        colSwmOwner.setCellValueFactory(new PropertyValueFactory<>("ownerEmail"));
        colSwmCanRead.setCellValueFactory(new PropertyValueFactory<>("canRead"));
        colSwmCanWrite.setCellValueFactory(new PropertyValueFactory<>("canWrite"));
        colSwmUpdated.setCellValueFactory(new PropertyValueFactory<>("updatedAtShort"));

        sharedWithMeTable.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> {
            boolean hasSel = (b != null);
            boolean canRead = hasSel && Boolean.TRUE.equals(b.canRead);
            boolean canWrite = hasSel && Boolean.TRUE.equals(b.canWrite);
            btnOpenShared.setDisable(!canRead);
            btnDownloadShared.setDisable(!canRead);
            btnSaveShared.setDisable(!canWrite);
            if (sharedContentArea != null){
                sharedContentArea.setEditable(canWrite);
            }
        });

        // Owned files
        colOwnId.setCellValueFactory(new PropertyValueFactory<>("id"));
        colOwnName.setCellValueFactory(new PropertyValueFactory<>("filename"));
        colOwnSize.setCellValueFactory(new PropertyValueFactory<>("sizeBytes"));
        colOwnUpdated.setCellValueFactory(new PropertyValueFactory<>("updatedAtShort"));

        ownedFilesTable.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> {
            if (b == null) {
                selectedOwnedFileLabel.setText("(none)");
                currentSharesTable.getItems().clear();
                return;
            }
            selectedOwnedFileLabel.setText(b.filename + " (id=" + b.id + ")");
            try { refreshSharesForOwned(b.id); } catch (Exception e) { appendOwned("refresh shares error: " + e.getMessage()); }
        });

        // Current shares list
        colShareUserId.setCellValueFactory(new PropertyValueFactory<>("sharedWithUserId"));
        colShareEmail.setCellValueFactory(new PropertyValueFactory<>("sharedWithEmail"));
        colShareRead.setCellValueFactory(new PropertyValueFactory<>("canRead"));
        colShareWrite.setCellValueFactory(new PropertyValueFactory<>("canWrite"));
        colShareCreated.setCellValueFactory(new PropertyValueFactory<>("createdAtShort"));

        // Default button states
        btnOpenShared.setDisable(true);
        btnDownloadShared.setDisable(true);
        btnSaveShared.setDisable(true);
    }

    // ===== Tab 1: Shared with Me =====
    @FXML private void onRefreshSharedClick() {
        try { refreshSharedWithMe(); } catch (Exception e) { alert("Refresh failed", e.getMessage()); }
    }

    private void refreshSharedWithMe() throws Exception {
        setStatusShared("Loading shared files…");
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(LB_BASE_URL + "/api/shared-with-me"))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + session.token())
                .GET()
                .build();
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(res -> {
                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    Type t = new TypeToken<List<SharedItem>>(){}.getType();
                    List<SharedItem> items = gson.fromJson(res.body(), t);
                    items.forEach(SharedItem::normalize);

                    // --- SYNC into SQLite (shares_cache) ---
                    String syncIso = db.startSyncCycleIso();
                    try {
                        db.beginTx();
                        for (SharedItem it : items) {
                            db.upsertSharesCache(
                                it.id,
                                it.filename,
                                it.ownerId != null ? it.ownerId : -1L,
                                it.ownerEmail,
                                it.sizeBytes,
                                it.updatedAt,
                                Boolean.TRUE.equals(it.canRead),
                                Boolean.TRUE.equals(it.canWrite),
                                syncIso
                            );
                        }
                        db.finalizeSharesCache(syncIso);
                        db.commitTx();
                    } catch (Exception ex) {
                        db.rollbackTxQuiet();
                        appendShared("cache sync error (SWM): " + ex.getMessage());
                    }

                    Platform.runLater(() -> {
                        sharedWithMeTable.getItems().setAll(items);
                        setStatusShared("Loaded " + items.size() + " shared file(s).");
                    });
                } else {
                    appendShared("HTTP " + res.statusCode() + ": " + res.body());
                    // ---- FALLBACK: load from cache ----
                    loadSharedWithMeFromCache();
                    setStatusShared("Loaded from local cache (HTTP failed).");
                }
            })
            .exceptionally(err -> {
                appendShared("HTTP error: " + err.getMessage());
                // ---- FALLBACK: load from cache ----
                loadSharedWithMeFromCache();
                setStatusShared("Loaded from local cache (network error).");
                return null;
            });
    }

    private void loadSharedWithMeFromCache() {
        try {
            var rows = db.listSharesCacheForUi(); // [file_id, filename, owner_email, can_read, can_write, updated_at]
            List<SharedItem> items = new ArrayList<>();
            for (String[] r : rows) {
                SharedItem it = new SharedItem();
                it.id = tryParseLong(r[0]);
                it.filename = r[1];
                it.ownerEmail = r[2];
                it.canRead = "1".equals(r[3]) || "true".equalsIgnoreCase(r[3]);
                it.canWrite = "1".equals(r[4]) || "true".equalsIgnoreCase(r[4]);
                it.updatedAt = r[5];
                items.add(it);
            }
            Platform.runLater(() -> sharedWithMeTable.getItems().setAll(items));
        } catch (Exception e) {
            appendShared("cache load error (SWM): " + e.getMessage());
        }
    }

    @FXML private void onOpenSharedClick() {
        SharedItem it = sharedWithMeTable.getSelectionModel().getSelectedItem();
        if (it == null) { alert("No selection", "Choose a file first."); return; }
        if (!Boolean.TRUE.equals(it.canRead)) { alert("Forbidden", "You do not have READ permission."); return; }
        // Clear editor, then request
        setEditorText("Loading…");
        requestRead(it.id, it.filename);
    }

    @FXML private void onDownloadSharedClick() {
        SharedItem it = sharedWithMeTable.getSelectionModel().getSelectedItem();
        if (it == null) { alert("No selection", "Choose a file first."); return; }
        if (!Boolean.TRUE.equals(it.canRead)) { alert("Forbidden", "You do not have READ permission."); return; }
        requestExport(it.id, it.filename);
    }

    @FXML private void onSaveSharedClick() {
        SharedItem it = sharedWithMeTable.getSelectionModel().getSelectedItem();
        if (it == null) { alert("No selection", "Choose a file first."); return; }
        if (!Boolean.TRUE.equals(it.canWrite)) { alert("Forbidden", "You do not have WRITE permission."); return; }
        String content = (sharedContentArea == null || sharedContentArea.getText() == null) ? "" : sharedContentArea.getText();
        requestWrite(it.id, it.filename, content);
    }

    // ===== Tab 2: Manage Shares =====
    @FXML private void onRefreshOwnedClick() {
        try { refreshOwnedFiles(); } catch (Exception e) { alert("Refresh failed", e.getMessage()); }
    }

    private void refreshOwnedFiles() throws Exception {
        setStatusOwned("Loading my files…");
        String url = LB_BASE_URL + "/api/files?ownerId=" + session.userId();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + session.token())
                .GET()
                .build();
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(res -> {
                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    Type t = new TypeToken<List<OwnedFile>>(){}.getType();
                    List<OwnedFile> items = gson.fromJson(res.body(), t);
                    items.forEach(OwnedFile::normalize);

                    // --- SYNC into SQLite (files_cache) ---
                    String syncIso = db.startSyncCycleIso();
                    try {
                        db.beginTx();
                        for (OwnedFile f : items) {
                            db.upsertFilesCache(
                                f.id,
                                session.userId(),        // owner is me for this endpoint
                                f.filename,
                                f.sizeBytes,
                                f.updatedAt,
                                syncIso
                            );
                        }
                        db.finalizeFilesCache(syncIso);
                        db.commitTx();
                    } catch (Exception ex) {
                        db.rollbackTxQuiet();
                        appendOwned("cache sync error (files): " + ex.getMessage());
                    }

                    Platform.runLater(() -> {
                        ownedFilesTable.getItems().setAll(items);
                        setStatusOwned("Loaded " + items.size() + " file(s).");
                    });
                } else {
                    appendOwned("HTTP " + res.statusCode() + ": " + res.body());
                    // ---- FALLBACK: load from cache ----
                    loadOwnedFilesFromCache();
                    setStatusOwned("Loaded from local cache (HTTP failed).");
                }
            })
            .exceptionally(err -> {
                appendOwned("HTTP error: " + err.getMessage());
                // ---- FALLBACK: load from cache ----
                loadOwnedFilesFromCache();
                setStatusOwned("Loaded from local cache (network error).");
                return null;
            });
    }

    private void loadOwnedFilesFromCache() {
        try {
            var rows = db.listFilesCacheForUi(); // [id, filename, size_bytes, updated_at]
            List<OwnedFile> items = new ArrayList<>();
            for (String[] r : rows) {
                OwnedFile f = new OwnedFile();
                f.id = tryParseLong(r[0]);
                f.filename = r[1];
                f.sizeBytes = tryParseLong(r[2]);
                f.updatedAt = r[3];
                items.add(f);
            }
            Platform.runLater(() -> ownedFilesTable.getItems().setAll(items));
        } catch (Exception e) {
            appendOwned("cache load error (files): " + e.getMessage());
        }
    }

    @FXML private void onRefreshSharesForOwnedClick() {
        OwnedFile f = ownedFilesTable.getSelectionModel().getSelectedItem();
        if (f == null) { alert("No file selected", "Pick one of your files first."); return; }
        try { refreshSharesForOwned(f.id); } catch (Exception e) { alert("Error", e.getMessage()); }
    }

    private void refreshSharesForOwned(long fileId) throws Exception {
        // (Owner shares management stays live-only from LB; no cache for this table)
        setStatusOwned("Loading shares for fileId=" + fileId + " …");
        String url = LB_BASE_URL + "/api/shares?ownerId=" + session.userId();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + session.token())
                .GET()
                .build();
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(res -> {
                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    Type t = new TypeToken<List<ShareRow>>(){}.getType();
                    List<ShareRow> allRows = gson.fromJson(res.body(), t);
                    List<ShareRow> rowsForThis = new ArrayList<>();
                    for (ShareRow r : allRows) if (Objects.equals(r.fileId, fileId)) rowsForThis.add(r);
                    rowsForThis.forEach(ShareRow::normalize);
                    Platform.runLater(() -> {
                        currentSharesTable.getItems().setAll(rowsForThis);
                        setStatusOwned("Shares: " + rowsForThis.size() + " row(s).");
                    });
                } else {
                    appendOwned("HTTP " + res.statusCode() + ": " + res.body());
                    setStatusOwned("Failed to load shares.");
                }
            })
            .exceptionally(err -> { appendOwned("HTTP error: " + err.getMessage()); setStatusOwned("Error."); return null; });

    }

    @FXML
    private void onGrantShareClick() {
        OwnedFile f = ownedFilesTable.getSelectionModel().getSelectedItem();
        if (f == null) { alert("No file selected", "Pick one of your files."); return; }

        String idText = (targetUserIdField.getText() == null) ? "" : targetUserIdField.getText().trim();
        if (idText.isBlank()) { alert("Missing user id", "Enter the target user's numeric id."); return; }

        long targetUserId;
        try {
            targetUserId = Long.parseLong(idText);
            if (targetUserId <= 0) throw new NumberFormatException("id must be positive");
        } catch (NumberFormatException nfe) {
            alert("Invalid user id", "User id must be a positive integer.");
            return;
        }

        boolean r = chkRead.isSelected();
        boolean w = chkWrite.isSelected();
        if (w && !r) r = true; // write implies read

    try {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fileId", f.id);
        body.put("targetUserId", targetUserId);
        body.put("canRead", r);
        body.put("canWrite", w);
        String json = new com.google.gson.Gson().toJson(body);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(LB_BASE_URL + "/api/shares"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + session.token())
                .POST(HttpRequest.BodyPublishers.ofString(json, java.nio.charset.StandardCharsets.UTF_8))
                .build();

        // === GUI-side delay (like Create) ===
        long delayMs = guiDelayMs();
        long secs = Math.round(delayMs / 1000.0);
        setStatusOwned("Granting/updating share… (delaying ~" + secs + "s)");

        new Thread(() -> {
            try {
                Thread.sleep(delayMs);
                http.sendAsync(req, HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8))
                    .thenAccept(res -> Platform.runLater(() -> {
                        if (res.statusCode() >= 200 && res.statusCode() < 300) {
                            setStatusOwned("Share granted/updated.");
                            try { refreshSharesForOwned(f.id); } catch (Exception ignore) {}
                        } else {
                            appendOwned("Grant failed HTTP " + res.statusCode() + ": " + res.body());
                            alert("Grant failed", res.body());
                            setStatusOwned("Grant failed.");
                        }
                    }))
                    .exceptionally(err -> { appendOwned("HTTP error: " + err.getMessage()); setStatusOwned("Grant failed."); return null; });
            } catch (Exception e) {
                appendOwned("Grant error: " + e.getMessage());
                Platform.runLater(() -> alert("Grant error", e.getMessage()));
            }
        }, "grant-share-delay").start();

    } catch (Exception e) {
        alert("Error", e.getMessage());
    }
    }

    @FXML
    private void onRevokeShareClick() {
        OwnedFile f = ownedFilesTable.getSelectionModel().getSelectedItem();
        if (f == null) { alert("No file selected", "Pick one of your files."); return; }

        Long targetUserId = null;

        String idText = (targetUserIdField.getText() == null) ? "" : targetUserIdField.getText().trim();
        if (!idText.isBlank()) {
            try {
                long parsed = Long.parseLong(idText);
                if (parsed > 0) targetUserId = parsed;
            } catch (NumberFormatException ignore) {}
        }

        if (targetUserId == null) {
            ShareRow sel = currentSharesTable.getSelectionModel().getSelectedItem();
            if (sel != null && sel.sharedWithUserId != null && sel.sharedWithUserId > 0) {
                targetUserId = sel.sharedWithUserId;
            }
        }

        if (targetUserId == null) {
            alert("Missing user id", "Type the user id or select a share row to revoke.");
            return;
        }

        try {
            String url = LB_BASE_URL + "/api/shares/" + f.id + "?targetUserId=" + targetUserId;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + session.token())
                    .DELETE()
                    .build();

            setStatusOwned("Revoking share…");
            http.sendAsync(req, HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8))
                .thenAccept(res -> Platform.runLater(() -> {
                    if (res.statusCode() >= 200 && res.statusCode() < 300) {
                        setStatusOwned("Share revoked.");
                        try { refreshSharesForOwned(f.id); } catch (Exception ignore) {}
                    } else {
                        appendOwned("Revoke failed HTTP " + res.statusCode() + ": " + res.body());
                        alert("Revoke failed", res.body());
                        setStatusOwned("Revoke failed.");
                    }
                }))
                .exceptionally(err -> { appendOwned("HTTP error: " + err.getMessage()); setStatusOwned("Revoke failed."); return null; });

        } catch (Exception e) {
            alert("Error", e.getMessage());
        }
    }

    // ===== MQTT ops (Open/Download/Save) =====
    private void ensureMqtt() throws Exception {
        if (mqtt == null) mqtt = new GuiMqttClient(MqttConfig.BROKER_HOST, MqttConfig.BROKER_PORT);
        if (!mqtt.isConnected()) {
            mqtt.connect();
            appendShared("[MQTT] Connected " + MqttConfig.BROKER_HOST + ":" + MqttConfig.BROKER_PORT);
            mqtt.subscribe(MqttConfig.GUI_FILES_RESPONSE, sharedListener());
            appendShared("[MQTT] Subscribed: " + MqttConfig.GUI_FILES_RESPONSE);
        }
    }

    private IMqttMessageListener sharedListener() {
        return (String topic, MqttMessage message) -> {
            String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
            appendShared("[LB→GUI] " + payload);
            try {
                FileManagerController.MqttFileResponse resp = JsonUtil.fromJson(payload, FileManagerController.MqttFileResponse.class);
                if (resp == null || resp.correlationId == null) return;

                // Handle QUEUED for user feedback
                if ("QUEUED".equalsIgnoreCase(resp.status)) {
                    setStatusShared((resp.message == null || resp.message.isBlank()) ? "Job queued." : resp.message);
                    return;
                }

                Consumer<FileManagerController.MqttFileResponse> h = pendingByCorr.remove(resp.correlationId);
                if (h != null) Platform.runLater(() -> h.accept(resp));

            } catch (Exception e) { appendShared("parse error: " + e.getMessage()); }
        };
    }

    private void requestRead(long fileId, String filename) {
        try {
            ensureMqtt();
            String corr = UUID.randomUUID().toString();
            FileManagerController.ReadReq req = new FileManagerController.ReadReq();
            req.correlationId = corr;
            req.action = "READ";
            req.fileId = fileId;
            req.replyTo = MqttConfig.GUI_FILES_RESPONSE;
            req.actorId = session.userId();
            mqtt.publishJson(MqttConfig.GUI_FILES_READ, JsonUtil.toJson(req));
            setStatusShared("Reading " + filename + " …");

            pendingByCorr.put(corr, resp -> {
                if ("COMPLETED".equalsIgnoreCase(resp.status) && resp.contentBase64 != null) {
                    String text = decodeBase64Utf8(resp.contentBase64);
                    setEditorText(text);
                    setStatusShared("READ completed" + (resp.physicalPath != null && !resp.physicalPath.isBlank() ? " (" + resp.physicalPath + ")" : "."));
                } else {
                    String msg = (resp.message == null) ? "" : resp.message;
                    if ("ERROR".equalsIgnoreCase(resp.status) || "FAILED".equalsIgnoreCase(resp.status)) {
                        alert("READ failed", msg);
                        setStatusShared("READ failed: " + msg);
                    } else {
                        setStatusShared("READ completed (no content?)");
                    }
                }
            });
        } catch (Exception e) {
            alert("READ error", e.getMessage());
        }
    }

private void requestExport(long fileId, String filename) {
    try {
        ensureMqtt();
        String corr = UUID.randomUUID().toString();
        FileManagerController.ExportReq req = new FileManagerController.ExportReq();
        req.correlationId = corr;
        req.action = "EXPORT";
        req.fileId = fileId;
        req.replyTo = MqttConfig.GUI_FILES_RESPONSE;
        req.actorId = session.userId();

        // Register handler before publish
        pendingByCorr.put(corr, resp -> {
            if ("COMPLETED".equalsIgnoreCase(resp.status)) {
                setStatusShared("Export complete" + (resp.exportPath != null ? " -> " + resp.exportPath : ""));
            } else {
                String msg = (resp.message == null) ? "" : resp.message;
                alert("EXPORT failed", msg);
                setStatusShared("EXPORT failed: " + msg);
            }
        });

        // === GUI-side delay (like Create) ===
        long delayMs = guiDelayMs();
        long secs = Math.round(delayMs / 1000.0);
        setStatusShared("Exporting " + filename + " … (delaying ~" + secs + "s)");

        String payload = JsonUtil.toJson(req);
        new Thread(() -> {
            try {
                Thread.sleep(delayMs);
                mqtt.publishJson(MqttConfig.GUI_FILES_EXPORT, payload);
                appendShared("[GUI→LB] EXPORT (delayed) " + filename + " corr=" + corr);
            } catch (Exception e) {
                appendShared("EXPORT error: " + e.getMessage());
                Platform.runLater(() -> alert("EXPORT error", e.getMessage()));
            }
        }, "shared-export-delay").start();
    } catch (Exception e) {
        alert("EXPORT error", e.getMessage());
    }
}

    private void requestWrite(long fileId, String filename, String content) {
        try {
            ensureMqtt();
            String corr = UUID.randomUUID().toString();
            FileManagerController.WriteReq req = new FileManagerController.WriteReq();
            req.correlationId = corr;
            req.action = "WRITE";
            req.fileId = fileId;
            req.replyTo = MqttConfig.GUI_FILES_RESPONSE;
            req.actorId = session.userId();
            req.contentBase64 = java.util.Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
            mqtt.publishJson(MqttConfig.GUI_FILES_WRITE, JsonUtil.toJson(req));
            setStatusShared("Saving " + filename + " …");

            pendingByCorr.put(corr, resp -> {
                if ("COMPLETED".equalsIgnoreCase(resp.status)) {
                    setStatusShared("Save completed" + (resp.physicalPath != null ? " -> " + resp.physicalPath : ""));
                    // After successful write, refresh SWM list and cache
                    Platform.runLater(() -> {
                        try { refreshSharedWithMe(); } catch (Exception ignore) {}
                    });
                } else {
                    String msg = (resp.message == null) ? "" : resp.message;
                    alert("WRITE failed", msg);
                    setStatusShared("WRITE failed: " + msg);
                }
            });
        } catch (Exception e) {
            alert("WRITE error", e.getMessage());
        }
    }

    // ===== Window controls =====
    @FXML
    private void onCloseWindow() {
        try { if (mqtt != null) mqtt.disconnectQuietly(); } catch (Exception ignore) {}
        ((javafx.stage.Stage) tabs.getScene().getWindow()).close();
    }

    // ===== UI helpers =====
    private void setStatusShared(String s) {
        if (statusShared != null) Platform.runLater(() -> statusShared.setText(s));
    }
    private void appendShared(String s) {
        if (logShared == null) return;
        Platform.runLater(() -> {
            if (logShared.getText() == null || logShared.getText().isBlank()) logShared.setText(s);
            else logShared.appendText("\n" + s);
        });
    }
    private void setStatusOwned(String s) {
        if (statusOwned != null) Platform.runLater(() -> statusOwned.setText(s));
    }
    private void appendOwned(String s) {
        if (logOwned == null) return;
        Platform.runLater(() -> {
            if (logOwned.getText() == null || logOwned.getText().isBlank()) logOwned.setText(s);
            else logOwned.appendText("\n" + s);
        });
    }
    private void alert(String title, String msg) {
        Platform.runLater(() -> {
            Alert a = new Alert(Alert.AlertType.INFORMATION);
            a.setTitle(title); a.setHeaderText(title); a.setContentText(msg);
            a.showAndWait();
        });
    }
    private static String encode(String v) {
        try { return java.net.URLEncoder.encode(v, java.nio.charset.StandardCharsets.UTF_8); }
        catch (Exception e) { return v; }
    }

    private void setEditorText(String text) {
        if (sharedContentArea == null) return;
        Platform.runLater(() -> sharedContentArea.setText(text == null ? "" : text));
    }
    private static String decodeBase64Utf8(String b64) {
        try {
            byte[] data = java.util.Base64.getDecoder().decode(b64);
            return new String(data, StandardCharsets.UTF_8);
        } catch (Exception e) { return ""; }
    }

    private static Long tryParseLong(String s) {
        try { return (s == null || s.isBlank()) ? null : Long.parseLong(s.trim()); }
        catch (Exception e) { return null; }
    }

    // ===== Models (matching your LB JSON) =====
    public static class SharedItem {
        public Long id;
        public String filename;
        public Long ownerId;
        public String ownerEmail;
        public Long sizeBytes;
        public String updatedAt;
        public Boolean canRead;
        public Boolean canWrite;

        public String getFilename() { return filename; }
        public String getOwnerEmail() { return ownerEmail; }
        public Long getId() { return id; }
        public Boolean getCanRead() { return canRead; }
        public Boolean getCanWrite() { return canWrite; }
        public String getUpdatedAtShort() { return shorten(updatedAt); }

        void normalize() { /* hook if needed */ }
    }

    public static class OwnedFile {
        public Long id;
        public String filename;
        public Long sizeBytes;
        public String updatedAt;

        public Long getId() { return id; }
        public String getFilename() { return filename; }
        public Long getSizeBytes() { return sizeBytes; }
        public String getUpdatedAtShort() { return shorten(updatedAt); }

        void normalize() { /* hook if needed */ }
    }

    public static class ShareRow {
        public Long fileId;
        public String filename;
        public Long sharedWithUserId;
        public String sharedWithEmail;
        public Boolean canRead;
        public Boolean canWrite;
        public String createdAt;

        public Long getSharedWithUserId() { return sharedWithUserId; }
        public String getSharedWithEmail() { return sharedWithEmail; }
        public Boolean getCanRead() { return canRead; }
        public Boolean getCanWrite() { return canWrite; }
        public String getCreatedAtShort() { return shorten(createdAt); }

        void normalize() { /* hook if needed */ }
    }

    private static String shorten(String iso) {
        if (iso == null || iso.isBlank()) return "";
        try {
            java.time.OffsetDateTime odt = java.time.OffsetDateTime.parse(iso);
            String d = odt.toLocalDate().toString();
            String t = odt.toLocalTime().toString();
            int idx = t.indexOf('.');
            if (idx > 0) t = t.substring(0, idx);
            if (t.length() > 5) t = t.substring(0, 5);
            return d + " " + t;
        } catch (Exception e) { return iso; }
    }
}