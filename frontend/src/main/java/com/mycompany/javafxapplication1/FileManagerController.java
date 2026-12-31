package com.mycompany.javafxapplication1;

import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TableColumn;
import javafx.stage.FileChooser;
import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.MqttMessage;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.Collections;

public class FileManagerController {

    // ---------- TableView (list user's files) ----------
    @FXML private TableView<FileMeta> filesTable;
    @FXML private TableColumn<FileMeta, Number> colId;
    @FXML private TableColumn<FileMeta, String> colName;
    @FXML private TableColumn<FileMeta, Number> colSize;
    @FXML private TableColumn<FileMeta, String> colUpdated;

    // Track the file currently opened in the editor (remote)
    private Long currentFileId = null;

    // ---------- Create-by-name UI ----------
    @FXML private TextField fileNameField;
    @FXML private Button createBtn;

    // ---------- Editor & logs ----------
    @FXML private Label statusLabel;
    @FXML private TextArea editorArea;
    @FXML private TextArea outputArea;

    // Optional legacy inputs (kept if still in FXML)
    @FXML private TextField openFileIdField;
    @FXML private TextField downloadFileIdField;
    @FXML private Button downloadBtn;
    @FXML private Button uploadBtn;    // optional in FXML; safe if null
    @FXML private Button deleteBtn;    // optional; safe if null

    // NEW: Save button reference (you were missing this)
    @FXML private Button saveBtn;      // <- ensure FXML has fx:id="saveBtn"

    // ---------- MQTT ----------
    private GuiMqttClient mqtt;
    private final AtomicBoolean responseSubAdded = new AtomicBoolean(false);

    private SessionContext session; // injected from parent

    // Correlations
    private volatile String pendingCreateCorrId = null;
    private volatile String pendingExportCorrId = null;
    private volatile String pendingReadCorrId   = null;
    private volatile String pendingWriteCorrId  = null;
    private volatile String pendingDeleteCorrId = null;

    // Auto-open after export (legacy path; not used for new Open/Save)
    private volatile Long   exportThenOpenFileId = null;
    private volatile String exportThenOpenFilename = null;

    // Local exported copy path (only used when user manually downloads)
    private volatile Path currentFilePath = null;

    // Upload state (CREATE -> WRITE chain)
    private volatile String pendingUploadCreateCorrId = null;
    private volatile Path   pendingUploadLocalPath     = null;
    private volatile String pendingUploadFilename      = null;
// --- Post-save auto-refresh guards ---
    private volatile boolean postWriteRefreshPending = false;
    private volatile String  lastSavedTextSent = null;
    private volatile Long    lastSavedFileId = null;
    // De-duplicate terminal popups/logs per correlationId
    private final Set<String> handledCorrIds =
            Collections.synchronizedSet(new HashSet<>());

    // Where GUI sees exported files
    private static final String EXPORTS_BASE = "/home/ntu-user/Downloads/mini-cloud-exports";
    // Chunk size (default 4 KiB here) - used to decide when to send WRITE_CHUNK
    private static final int CHUNK_SIZE = 4 * 1024;

    // LB HTTP
    private static final String LB_BASE_URL = "http://load-balancer:1234";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** Called by SecondaryController after loading this window */
    public void initSession(SessionContext session) { this.session = session; }
    /** GUI-side artificial delay helper (30–90s), matching Create flow. */
    private static long guiExportDelayMs() {
        long min = 30_000L, max = 90_000L;
        return min + java.util.concurrent.ThreadLocalRandom.current().nextLong(max - min + 1);
    }

    @FXML
    private void onOpenShareCenter() {
        try {
            javafx.fxml.FXMLLoader loader = new javafx.fxml.FXMLLoader(
                getClass().getResource("/com/mycompany/javafxapplication1/ShareCenter.fxml")
            );
            javafx.scene.Parent root = loader.load();

            Object ctrl = loader.getController();
            if (ctrl instanceof ShareCenterController) {
                ((ShareCenterController) ctrl).init(session);
            }

            javafx.stage.Stage stage = new javafx.stage.Stage();
            stage.setTitle("Share Center");
            stage.setScene(new javafx.scene.Scene(root, 720, 520));
            stage.setResizable(true);
            stage.show();

        } catch (Exception e) {
            e.printStackTrace();
            Platform.runLater(() -> {
                Alert a = new Alert(Alert.AlertType.ERROR, String.valueOf(e.getMessage()));
                a.setHeaderText("Failed to open Share Center");
                a.showAndWait();
            });
        }
    }

    @FXML
    private void initialize() {
        if (fileNameField != null) fileNameField.setText("demo.txt");
        append("[UI] File Manager ready.");
        setStatus("Ready.");

        if (colId != null)     colId.setCellValueFactory(c -> new javafx.beans.property.SimpleLongProperty(c.getValue().id != null ? c.getValue().id : 0));
        if (colName != null)   colName.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().filename != null ? c.getValue().filename : ""));
        if (colSize != null)   colSize.setCellValueFactory(c -> new javafx.beans.property.SimpleLongProperty(c.getValue().sizeBytes != null ? c.getValue().sizeBytes : 0));
        if (colUpdated != null)colUpdated.setCellValueFactory(c -> new javafx.beans.property.SimpleStringProperty(c.getValue().updatedAt != null ? c.getValue().updatedAt : ""));

        if (filesTable != null) {
            filesTable.setRowFactory(tv -> {
                TableRow<FileMeta> row = new TableRow<>();
                row.setOnMouseClicked(ev -> {
                    if (ev.getClickCount() == 2 && !row.isEmpty()) {
                        FileMeta fm = row.getItem();
                        onOpenSelected(fm);
                    }
                });
                return row;
            });

            filesTable.getSelectionModel().selectedItemProperty().addListener((obs, oldV, newV) -> {
                boolean hasSelOrOpen = (newV != null && newV.id != null) || (currentFileId != null);
                if (downloadBtn != null) downloadBtn.setDisable(!hasSelOrOpen);
                if (deleteBtn != null)   deleteBtn.setDisable(!hasSelOrOpen);
            });
        }

        if (deleteBtn != null) deleteBtn.setDisable(true);

        Platform.runLater(() -> {
            try { loadFilesList(); } catch (Exception e) { append("[ERROR] loadFilesList: " + e.getMessage()); }
        });

        if (fileNameField != null && createBtn != null) {
            fileNameField.textProperty().addListener((obs, oldV, newV) -> {
                String name = (newV == null) ? "" : newV.trim();
                boolean dupe = !name.isBlank() && nameExistsInTable(name);
                createBtn.setDisable(dupe || name.isBlank());
                if (dupe) setStatus("A file with that name already exists.");
                else setStatus("Ready.");
            });
        }
    }

    // ==========================================================
    // Create (with client-side duplicate-precheck)
    // ==========================================================
    @FXML
    private void onCreateFileClick() {
        try {
            ensureMqttConnectedAndSubscribed();

            String filename = (fileNameField != null && fileNameField.getText() != null)
                    ? fileNameField.getText().trim() : "";
            if (filename.isBlank()) {
                alert("Missing file name", "Please enter a file name (e.g., demo.txt).");
                return;
            }

            if (nameExistsInTable(filename)) {
                alert("Duplicate name", "You already have a file named '" + filename + "'. Choose another name.");
                return;
            }

            long ownerId = (session != null ? session.userId() : -1L);
            if (ownerId <= 0) {
                alert("No session", "Could not determine your user id. Please log in again.");
                return;
            }

            String correlationId = UUID.randomUUID().toString();
            pendingCreateCorrId = correlationId;

            CreateReq req = new CreateReq();
            req.action = "CREATE";
            req.ownerId = ownerId;
            req.user = (session != null ? session.displayName() : "unknown");
            req.fileName = filename;
            req.mimeType = guessMimeType(filename);
            req.replyTo = MqttConfig.GUI_FILES_RESPONSE;
            req.correlationId = correlationId;

            if (createBtn != null) createBtn.setDisable(true);

            // GUI-side artificial delay (kept as in your code)
            long min = 30_000L, max = 90_000L;
            long delayMs = min + ThreadLocalRandom.current().nextLong(max - min + 1);
            long secs = Math.round(delayMs / 1000.0);

            setStatus("Creating… (delaying locally ~" + secs + "s)");
            append("[GUI] Artificial delay: ~" + secs + " seconds before sending CREATE…");

            new Thread(() -> {
                try {
                    Thread.sleep(delayMs);
                    String payload = JsonUtil.toJson(req);
                    mqtt.publishJson(MqttConfig.GUI_FILES_REQUEST, payload);

                    Platform.runLater(() -> {
                        setStatus("CREATE sent. Waiting for LB/FP…");
                        append("[GUI→LB] CREATE published (corr=" + correlationId + "): " + payload);
                    });
                } catch (Exception e) {
                    e.printStackTrace();
                    Platform.runLater(() -> {
                        if (createBtn != null) createBtn.setDisable(false);
                        alert("CREATE error", e.getMessage());
                    });
                }
            }, "gui-create-delay").start();

        } catch (Exception e) {
            e.printStackTrace();
            if (createBtn != null) createBtn.setDisable(false);
            alert("MQTT error", e.getMessage());
        }
    }

    // ==========================================================
    // UPLOAD (choose local file -> CREATE -> WRITE)
    // ==========================================================
    @FXML
    private void onUploadClick() {
        try {
            ensureMqttConnectedAndSubscribed();

            FileChooser chooser = new FileChooser();
            chooser.setTitle("Select a file to upload");
            chooser.getExtensionFilters().addAll(
                    new FileChooser.ExtensionFilter("All files", "*.*"),
                    new FileChooser.ExtensionFilter("Text", "*.txt", "*.csv", "*.json")
            );
            File selected = chooser.showOpenDialog(null);
            if (selected == null) return;

            Path localPath = selected.toPath();
            String filename = selected.getName();
            if (filename == null || filename.isBlank()) {
                alert("Invalid file", "Selected file has no name.");
                return;
            }

            if (nameExistsInTable(filename)) {
                alert("Duplicate name", "You already have a file named '" + filename + "'. Choose another name.");
                return;
            }

            long ownerId = (session != null ? session.userId() : -1L);
            if (ownerId <= 0) {
                alert("No session", "Could not determine your user id. Please log in again.");
                return;
            }

            String corr = UUID.randomUUID().toString();
            pendingUploadCreateCorrId = corr;
            pendingUploadLocalPath = localPath;
            pendingUploadFilename = filename;

            CreateReq req = new CreateReq();
            req.correlationId = corr;
            req.action = "CREATE";
            req.ownerId = ownerId;
            req.user = (session != null ? session.displayName() : "unknown");
            req.fileName = filename;
            req.mimeType = guessMimeType(filename);
            req.replyTo  = MqttConfig.GUI_FILES_RESPONSE;

            if (uploadBtn != null) uploadBtn.setDisable(true);
            setStatus("Uploading… (step 1/2: creating metadata)");
            mqtt.publishJson(MqttConfig.GUI_FILES_REQUEST, JsonUtil.toJson(req));
            append("[GUI→LB] UPLOAD/CREATE published (corr=" + corr + ") filename=" + filename);

        } catch (Exception e) {
            e.printStackTrace();
            alert("Upload error", e.getMessage());
        }
    }

    /** Helper for Upload step 2: WRITE file content from local path */
    private void requestWriteFromPath(long fileId, Path localPath) throws Exception {
        ensureMqttConnectedAndSubscribed();

        byte[] data = Files.readAllBytes(localPath);
        long totalSize = data.length;

        // Disable Save while any WRITE is in-flight
        if (saveBtn != null) saveBtn.setDisable(true);

        if (totalSize > CHUNK_SIZE) {
            setStatus("Uploading in chunks…");
            requestWriteChunked(fileId, data, totalSize);
            return;
        }

        String corr = UUID.randomUUID().toString();
        pendingWriteCorrId = corr;

        String b64 = Base64.getEncoder().encodeToString(data);

        WriteReq req = new WriteReq();
        req.correlationId = corr;
        req.action = "WRITE";
        req.fileId = fileId;
        req.replyTo = MqttConfig.GUI_FILES_RESPONSE;
        req.contentBase64 = b64;
        req.actorId = (session != null ? session.userId() : -1L);

        setStatus("Uploading… (single WRITE)");
        mqtt.publishJson(MqttConfig.GUI_FILES_WRITE, JsonUtil.toJson(req));
        append("[GUI→LB] UPLOAD/WRITE published (corr=" + corr + ") fileId=" + fileId + " bytes=" + data.length);
    }

    /** Send file content in CHUNK_SIZE pieces via MQTT (WRITE_CHUNK). */
    private void requestWriteChunked(long fileId, byte[] data, long totalSize) throws Exception {
        ensureMqttConnectedAndSubscribed();

        final int total = (int) Math.ceil((double) data.length / (double) CHUNK_SIZE);
        if (total <= 0) throw new IllegalArgumentException("Empty payload for chunked write");

        setStatus("Uploading in chunks… (0/" + total + ")");
        append("[GUI→LB] WRITE_CHUNK start | fileId=" + fileId + " totalChunks=" + total + " chunkSize=" + CHUNK_SIZE);

        for (int i = 0; i < total; i++) {
            int start = i * CHUNK_SIZE;
            int end   = Math.min(start + CHUNK_SIZE, data.length);
            int len   = end - start;

            byte[] slice = new byte[len];
            System.arraycopy(data, start, slice, 0, len);

            boolean isFinal = (i == total - 1);
            String corr = java.util.UUID.randomUUID().toString();
            if (isFinal) {
                // final corr handled by WRITE branch
                pendingWriteCorrId = corr;
            }

            WriteReq req = new WriteReq();
            req.correlationId = corr;
            req.action = "WRITE_CHUNK";
            req.fileId = fileId;
            req.replyTo = MqttConfig.GUI_FILES_RESPONSE;
            req.contentBase64 = java.util.Base64.getEncoder().encodeToString(slice);
            req.actorId = (session != null ? session.userId() : -1L);

            // chunking fields
            req.chunkIndex = i;
            req.totalChunks = total;
            req.chunkSize = CHUNK_SIZE;
            req.isFinal = isFinal;

            mqtt.publishJson(MqttConfig.GUI_FILES_WRITE, JsonUtil.toJson(req));
            append("[GUI→LB] WRITE_CHUNK published (corr=" + corr + ") fileId=" + fileId +
                   " idx=" + i + "/" + (total - 1) + " bytes=" + len + (isFinal ? " [final]" : ""));

            final int progress = i + 1;
            Platform.runLater(() ->
                setStatus("Uploading in chunks… (" + progress + "/" + total + ")")
            );

            // Optional tiny pacing to reduce lock contention (uncomment if needed)
            // Thread.sleep(2);
        }
    }

    // ==========================================================
    // Table: Refresh list (+ optional reselect)
    // ==========================================================
    @FXML
    private void onRefreshClick() {
        try { loadFilesList(currentFileId); } catch (Exception e) { alert("Refresh failed", e.getMessage()); }
    }

    private void loadFilesList() throws Exception { loadFilesList(null); }

    private void loadFilesList(Long reselectId) throws Exception {
        if (session == null) throw new IllegalStateException("No session context");
        long ownerId = session.userId();
        String url = LB_BASE_URL + "/api/files?ownerId=" + ownerId;

        String token = getAuthTokenFromSession();
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(url)).header("Accept", "application/json");
        if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);

        setStatus("Loading files…");
        HttpResponse<String> resp = HTTP.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
        int code = resp.statusCode();
        String body = resp.body();
        append("[LB] GET " + url + " -> HTTP " + code);
        if (code < 200 || code >= 300) throw new RuntimeException("LB error HTTP " + code + ": " + body);

        FileMeta[] arr = JsonUtil.fromJson(body, FileMeta[].class);
        Platform.runLater(() -> {
            filesTable.getItems().clear();
            if (arr != null) for (FileMeta fm : arr) if (fm != null) filesTable.getItems().add(fm);
            setStatus("Loaded " + filesTable.getItems().size() + " files.");
            reselectById(reselectId);
        });
    }

    // ==========================================================
    // Actions on selected row
    // ==========================================================
    @FXML
    private void onOpenSelectedClick() {
        FileMeta fm = (filesTable != null) ? filesTable.getSelectionModel().getSelectedItem() : null;
        if (fm == null || fm.id == null) { alert("Nothing selected", "Select a file in the table first."); return; }
        onOpenSelected(fm);
    }

    @FXML
    private void onDownloadSelectedClick() {
        try {
            Long fileId = null;
            FileMeta sel = (filesTable != null) ? filesTable.getSelectionModel().getSelectedItem() : null;
            if (sel != null && sel.id != null) {
                fileId = sel.id;
            } else if (currentFileId != null) {
                fileId = currentFileId;
            }
            if (fileId == null) {
                alert("Nothing to download", "Select a file or open one first, then Download.");
                return;
            }
            requestExport(fileId, /*autoOpen*/ false, /*knownFilename*/ null);
        } catch (Exception e) {
            alert("Download failed", e.getMessage());
        }
    }

    /** OPEN via MQTT READ (no export) */
    private void onOpenSelected(FileMeta fm) {
        try {
            if (fm.filename == null || fm.filename.isBlank()) {
                String resolved = resolveFilename(fm.id);
                if (resolved == null || resolved.isBlank()) { alert("Not found", "Could not resolve filename for ID " + fm.id); return; }
                fm.filename = resolved;
            }
            currentFileId   = fm.id;
            currentFilePath = null; // ensure we do not write local copies on Save
            requestRead(fm.id);     // ← READ from FP
        } catch (Exception e) {
            e.printStackTrace();
            alert("Open failed", e.getMessage());
        }
    }

    // ==========================================================
    // Fallback Open/Download by ID (optional)
    // ==========================================================
    @FXML
    private void onOpenClick() {
        try {
            String idStr = (openFileIdField != null && openFileIdField.getText() != null) ? openFileIdField.getText().trim() : "";
            if (idStr.isBlank()) { alert("Missing File ID", "Enter the File ID."); return; }
            long fileId = Long.parseLong(idStr);
            currentFileId   = fileId;
            currentFilePath = null;
            requestRead(fileId);
        } catch (NumberFormatException nfe) { alert("Invalid File ID", "File ID must be a number."); }
          catch (Exception e) { alert("Open error", e.getMessage()); }
    }

    @FXML
    private void onDownloadClick() {
        try {
            String idStr = (downloadFileIdField != null && downloadFileIdField.getText() != null)
                    ? downloadFileIdField.getText().trim()
                    : (openFileIdField != null && openFileIdField.getText() != null ? openFileIdField.getText().trim() : "");
            Long fileId = null;
            if (!idStr.isBlank()) {
                fileId = Long.parseLong(idStr);
            } else if (currentFileId != null) {
                fileId = currentFileId;
            }
            if (fileId == null) { alert("Missing File ID", "Select/open a file or enter its id to download."); return; }
            requestExport(fileId, false, null);
        } catch (NumberFormatException nfe) { alert("Invalid File ID", "File ID must be a number."); }
          catch (Exception e) { alert("MQTT error", e.getMessage()); }
    }

    // ==========================================================
    // DELETE (selected or currently open)
    // ==========================================================
    @FXML
    private void onDeleteSelectedClick() {
        try {
            Long fileId = null;
            FileMeta sel = (filesTable != null) ? filesTable.getSelectionModel().getSelectedItem() : null;
            if (sel != null && sel.id != null) {
                fileId = sel.id;
            } else if (currentFileId != null) {
                fileId = currentFileId;
            }

            if (fileId == null) {
                alert("Nothing to delete", "Select a file in the table or open one first.");
                return;
            }

            String fname = (sel != null ? sel.filename : null);
            String label = (fname != null && !fname.isBlank()) ? ("'" + fname + "'") : ("ID " + fileId);

            Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
            confirm.setTitle("Confirm delete");
            confirm.setHeaderText("Delete " + label + "?");
            confirm.setContentText("This will remove the file from the server.");
            var result = confirm.showAndWait();
            if (result.isEmpty() || result.get() != ButtonType.OK) return;

            requestDelete(fileId);

        } catch (Exception e) {
            e.printStackTrace();
            alert("Delete error", e.getMessage());
        }
    }

    private void requestDelete(long fileId) throws Exception {
        ensureMqttConnectedAndSubscribed();
        String corr = UUID.randomUUID().toString();
        pendingDeleteCorrId = corr;

        DeleteReq req = new DeleteReq();
        req.correlationId = corr;
        req.action = "DELETE";
        req.fileId = fileId;
        req.ownerId = (session != null ? session.userId() : -1L); // include owner for LB validation
        req.actorId = (session != null ? session.userId() : -1L); // NEW
        req.replyTo = MqttConfig.GUI_FILES_RESPONSE;

        if (deleteBtn != null) deleteBtn.setDisable(true);
        setStatus("Deleting…");
        mqtt.publishJson(MqttConfig.GUI_FILES_REQUEST, JsonUtil.toJson(req));
        append("[GUI→LB] DELETE published (corr=" + corr + ") for fileId=" + fileId);
    }

    // ==========================================================
    // SAVE → MQTT WRITE to FP (no local filesystem)
    // ==========================================================
    @FXML
    private void onSaveClick() {
        try {
            if (currentFileId == null) { alert("No file open", "Open a file first (select in the table and click Open)."); return; }
            String content = editorArea.getText(); if (content == null) content = "";

            // Disable Save while a WRITE is in-flight
            if (saveBtn != null) saveBtn.setDisable(true);

            requestWrite(currentFileId, content);
            // Disable Save while a WRITE is in-flight

            // Track what we sent so we don't overwrite newer local edits with the post-SAVE READ
            lastSavedTextSent = content;
            lastSavedFileId   = currentFileId;
            postWriteRefreshPending = true;

            requestWrite(currentFileId, content);
        } catch (Exception e) {
            e.printStackTrace();
            if (saveBtn != null) saveBtn.setDisable(false);
            alert("Save error", e.getMessage());
        }
    }

    // ==========================================================
    // MQTT helpers: READ / WRITE / EXPORT
    // ==========================================================
    private void requestRead(long fileId) throws Exception {
        ensureMqttConnectedAndSubscribed();
        String corr = UUID.randomUUID().toString();
        pendingReadCorrId = corr;

        ReadReq req = new ReadReq();
        req.correlationId = corr;
        req.action = "READ";
        req.fileId = fileId;
        req.replyTo = MqttConfig.GUI_FILES_RESPONSE;
        req.actorId = (session != null ? session.userId() : -1L);

        setStatus("Reading…");
        mqtt.publishJson(MqttConfig.GUI_FILES_READ, JsonUtil.toJson(req));
        append("[GUI→LB] READ published (corr=" + corr + ") for fileId=" + fileId);
    }

    private void requestWrite(long fileId, String content) throws Exception {
        ensureMqttConnectedAndSubscribed();

        byte[] bytes = (content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8));
        long totalSize = bytes.length;

        if (totalSize > CHUNK_SIZE) {
            setStatus("Saving in chunks…");
            requestWriteChunked(fileId, bytes, totalSize);
            return;
        }

        String corr = UUID.randomUUID().toString();
        pendingWriteCorrId = corr;

        WriteReq req = new WriteReq();
        req.correlationId = corr;
        req.action = "WRITE";
        req.fileId = fileId;
        req.replyTo = MqttConfig.GUI_FILES_RESPONSE;
        req.contentBase64 = Base64.getEncoder().encodeToString(bytes);
        req.actorId = (session != null ? session.userId() : -1L);

        setStatus("Saving to server…");
        mqtt.publishJson(MqttConfig.GUI_FILES_WRITE, JsonUtil.toJson(req));
        append("[GUI→LB] WRITE published (corr=" + corr + ") for fileId=" + fileId + " bytes=" + bytes.length);
    }

    private void requestExport(long fileId, boolean autoOpen, String knownFilename) throws Exception {
        ensureMqttConnectedAndSubscribed();
        String corr = UUID.randomUUID().toString();
        pendingExportCorrId = corr;

        if (autoOpen) { exportThenOpenFileId = fileId; exportThenOpenFilename = knownFilename; }

        ExportReq req = new ExportReq();
        req.correlationId = corr;
        req.action = "EXPORT";
        req.fileId = fileId;
        req.replyTo = MqttConfig.GUI_FILES_RESPONSE;
        req.actorId = (session != null ? session.userId() : -1L);

        if (downloadBtn != null) downloadBtn.setDisable(true);

        // === GUI-side artificial delay (same as Create) ===
        long delayMs = guiExportDelayMs();
        long secs = Math.round(delayMs / 1000.0);
        setStatus(autoOpen ? ("Exporting (to open)… delaying ~" + secs + "s")
                           : ("Exporting… delaying ~" + secs + "s"));

        String payload = JsonUtil.toJson(req);
        new Thread(() -> {
            try {
                Thread.sleep(delayMs);
                mqtt.publishJson(MqttConfig.GUI_FILES_EXPORT, payload);
                Platform.runLater(() -> {
                    append("[GUI→LB] EXPORT (delayed) published (corr=" + corr + ") for fileId=" + fileId);
                });
            } catch (Exception e) {
                e.printStackTrace();
                Platform.runLater(() -> {
                    if (downloadBtn != null) downloadBtn.setDisable(false);
                    alert("EXPORT error", e.getMessage());
                });
            }
        }, "gui-export-delay").start();
    }

    // ==========================================================
    // HTTP: update size+updatedAt after WRITE
    // ==========================================================
    private void touchFileMeta(long fileId, long size) throws Exception {
        String url = LB_BASE_URL + "/api/files/" + fileId;
        String token = getAuthTokenFromSession();
        String body = "{\"sizeBytes\":" + size + "}";

        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json");
        if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);

        HttpResponse<String> resp = HTTP.send(b.PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new RuntimeException("Failed to update metadata: HTTP " + resp.statusCode() + " - " + resp.body());
        }
    }

    // ==========================================================
    // HTTP: resolve filename by id (used rarely now)
    // ==========================================================
    private String resolveFilename(long fileId) throws Exception {
        String url = LB_BASE_URL + "/api/files/" + fileId;
        String token = getAuthTokenFromSession();
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(url)).header("Accept", "application/json");
        if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);

        HttpResponse<String> resp = HTTP.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
        int code = resp.statusCode();
        String body = resp.body();
        append("[LB] GET " + url + " -> HTTP " + code);
        if (code < 200 || code >= 300) throw new RuntimeException("LB error HTTP " + code + ": " + body);

        String trimmed = (body == null ? "" : body.trim());
        if (trimmed.startsWith("{")) {
            FileMeta meta = JsonUtil.fromJson(trimmed, FileMeta.class);
            return (meta != null) ? meta.filename : null;
        } else if (trimmed.startsWith("[")) {
            FileMeta[] arr = JsonUtil.fromJson(trimmed, FileMeta[].class);
            if (arr != null) for (FileMeta m : arr) if (m != null && m.id != null && m.id == fileId) return m.filename;
            return null;
        } else {
            throw new RuntimeException("Unexpected JSON (neither object nor array).");
        }
    }

    // ==========================================================
    // MQTT sub: unified response handler (dedup with handledCorrIds)
    // ==========================================================
    private void ensureMqttConnectedAndSubscribed() throws Exception {
        if (mqtt == null) mqtt = new GuiMqttClient(MqttConfig.BROKER_HOST, MqttConfig.BROKER_PORT);
        if (!mqtt.isConnected()) {
            mqtt.connect();
            append("[MQTT] Connected to " + MqttConfig.BROKER_HOST + ":" + MqttConfig.BROKER_PORT);
        }
        if (responseSubAdded.compareAndSet(false, true)) {
            mqtt.subscribe(MqttConfig.GUI_FILES_RESPONSE, responseListener());
            append("[MQTT] Subscribed: " + MqttConfig.GUI_FILES_RESPONSE);
        }
    }

    private IMqttMessageListener responseListener() {
        return (String topic, MqttMessage message) -> {
            String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
            append("[LB→GUI] Response on " + topic + ":\n" + payload);

            try {
                MqttFileResponse resp = JsonUtil.fromJson(payload, MqttFileResponse.class);
                if (resp == null || resp.correlationId == null) return;

                if (handledCorrIds.contains(resp.correlationId)) return;

                final boolean isTransientNoChunks =
                        "FAILED".equalsIgnoreCase(resp.status) &&
                        (
                            (resp.error   != null && resp.error.toLowerCase().contains("no chunks dir")) ||
                            (resp.message != null && resp.message.toLowerCase().contains("no chunks dir"))
                        );

                // ------------- UPLOAD CREATE chain -------------
                if (pendingUploadCreateCorrId != null && pendingUploadCreateCorrId.equals(resp.correlationId)) {
                    if ("ERROR".equalsIgnoreCase(resp.status) || "FAILED".equalsIgnoreCase(resp.status)) {
                        Platform.runLater(() -> {
                            setStatus("UPLOAD CREATE " + resp.status + ": " + (resp.message != null ? resp.message : ""));
                            alert("Upload failed", (resp.message != null ? resp.message : "Unknown error"));
                            if (uploadBtn != null) uploadBtn.setDisable(false);
                        });
                        handledCorrIds.add(resp.correlationId);
                        pendingUploadCreateCorrId = null;
                        return;
                    }

                    if ("QUEUED".equalsIgnoreCase(resp.status) || "COMPLETED".equalsIgnoreCase(resp.status)) {
                        Long newId = resp.fileId;
                        if (newId != null && pendingUploadLocalPath != null) {
                            currentFileId = newId;
                            Path lp = pendingUploadLocalPath;

                            Platform.runLater(() -> setStatus("UPLOAD: writing content…"));
                            try {
                                requestWriteFromPath(newId, lp);
                            } catch (Exception e) {
                                alert("Upload failed", e.getMessage());
                            } finally {
                                handledCorrIds.add(resp.correlationId);
                                pendingUploadCreateCorrId = null;
                            }
                            return;
                        } else {
                            Platform.runLater(() -> setStatus("UPLOAD: CREATE ACK (waiting for fileId)…"));
                            return;
                        }
                    }

                    handledCorrIds.add(resp.correlationId);
                    pendingUploadCreateCorrId = null;
                    return;
                }

                // ------------- CREATE (normal) -------------
                if (pendingCreateCorrId != null && pendingCreateCorrId.equals(resp.correlationId)) {
                    if ("QUEUED".equalsIgnoreCase(resp.status)) {
                        Platform.runLater(() -> { setStatus("CREATE ACK (QUEUED)"); if (createBtn != null) createBtn.setDisable(false); });
                        return;
                    }
                    Platform.runLater(() -> {
                        if ("COMPLETED".equalsIgnoreCase(resp.status)) {
                            setStatus("CREATE COMPLETED: fileId=" + resp.fileId);
                            try { loadFilesList(resp.fileId); } catch (Exception ignore) {}
                        } else {
                            setStatus("CREATE " + resp.status + ": " + (resp.message != null ? resp.message : ""));
                            alert("Create failed", (resp.message != null ? resp.message : "Unknown error"));
                        }
                        if (createBtn != null) createBtn.setDisable(false);
                    });
                    handledCorrIds.add(resp.correlationId);
                    pendingCreateCorrId = null;
                    return;
                }

                // ------------- READ -------------
                if (pendingReadCorrId != null && pendingReadCorrId.equals(resp.correlationId)) {
                    if ("QUEUED".equalsIgnoreCase(resp.status)) {
                        Platform.runLater(() -> setStatus("READ ACK (QUEUED)…"));
                        return;
                    }

                    if (isTransientNoChunks) {
                        Platform.runLater(() -> setStatus("READ: awaiting assembly…"));
                        return;
                    }

                    Platform.runLater(() -> {
                        if ("COMPLETED".equalsIgnoreCase(resp.status) && resp.contentBase64 != null) {
                            try {
                                byte[] data = Base64.getDecoder().decode(resp.contentBase64);
                                editorArea.setText(new String(data, StandardCharsets.UTF_8));
                                setStatus("Opened for editing (remote).");
                                currentFilePath = null;
                            } catch (Exception e) {
                                alert("Open failed", "Could not decode content: " + e.getMessage());
                            }
                        } else {
                            setStatus("READ " + resp.status + ": " + (resp.message != null ? resp.message : ""));
                            if ("FAILED".equalsIgnoreCase(resp.status) || "ERROR".equalsIgnoreCase(resp.status)) {
                                alert("Open failed", (resp.message != null ? resp.message : "Unknown error"));
                            }
                        }
                    });
                    handledCorrIds.add(resp.correlationId);
                    pendingReadCorrId = null;
                    return;
                }

                // ------------- WRITE -------------
                if (pendingWriteCorrId != null && pendingWriteCorrId.equals(resp.correlationId)) {
                    if ("QUEUED".equalsIgnoreCase(resp.status)) {
                        Platform.runLater(() -> setStatus("SAVE ACK (QUEUED)…"));
                        return;
                    }

                    final boolean success = "COMPLETED".equalsIgnoreCase(resp.status);

                    Platform.runLater(() -> {
                        if (success) {
                            setStatus("Saved to server.");

                            if (currentFileId != null) {
                                try {
                                    long size;
                                    if (resp.sizeBytes != null) {
                                        size = resp.sizeBytes;  // authoritative from FP
                                    } else if (pendingUploadLocalPath != null) {
                                        size = Files.size(pendingUploadLocalPath);
                                    } else {
                                        size = (editorArea.getText() != null)
                                                ? editorArea.getText().getBytes(StandardCharsets.UTF_8).length
                                                : 0;
                                    }
                                    touchFileMeta(currentFileId, size);
                                    loadFilesList(currentFileId); // keep selection
                                } catch (Exception ignore) {}
                            }

                            if (uploadBtn != null) uploadBtn.setDisable(false);

                        } else {
                            setStatus("WRITE " + resp.status + ": " + (resp.message != null ? resp.message : ""));
                            alert("Save failed", (resp.message != null ? resp.message : "Unknown error"));
                            if (uploadBtn != null) uploadBtn.setDisable(false);
                        }
                    });

                    // NEW: auto-refresh from server after successful WRITE
                    if (success && currentFileId != null && resp.fileId != null && currentFileId.equals(resp.fileId)) {
                        new Thread(() -> {
                            try {
                                Thread.sleep(150);
                                requestRead(currentFileId);
                            } catch (Exception ignore) { }
                        }, "post-write-auto-read").start();
                    }

                    // Re-enable Save button now that WRITE finished (success or fail)
                    if (saveBtn != null) {
                        Platform.runLater(() -> saveBtn.setDisable(false));
                    }

                    handledCorrIds.add(resp.correlationId);
                    pendingWriteCorrId = null;
                    // Upload path cleanup after write completes/fails
                    pendingUploadLocalPath = null;
                    pendingUploadFilename = null;
                    return;
                }

                // ------------- EXPORT -------------
                if (pendingExportCorrId != null && pendingExportCorrId.equals(resp.correlationId)) {
                    if ("QUEUED".equalsIgnoreCase(resp.status)) { Platform.runLater(() -> setStatus("EXPORT ACK (QUEUED)…")); return; }
                    Platform.runLater(() -> {
                        if ("COMPLETED".equalsIgnoreCase(resp.status)) {
                            String exportedPath = (resp.exportPath != null && !resp.exportPath.isBlank())
                                    ? resp.exportPath
                                    : (EXPORTS_BASE + (exportThenOpenFilename != null ? ("/" + exportThenOpenFilename) : ""));
                            setStatus("Exported to: " + exportedPath);
                            if (downloadBtn != null) downloadBtn.setDisable(false);

                            if (exportThenOpenFileId != null && exportThenOpenFileId.equals(resp.fileId)) {
                                try {
                                    Path p = Paths.get(exportedPath);
                                    if (Files.exists(p) && Files.isRegularFile(p)) {
                                        byte[] data = Files.readAllBytes(p);
                                        editorArea.setText(new String(data, StandardCharsets.UTF_8));
                                        currentFilePath = p;
                                    }
                                } catch (Exception ignore) {}
                            }
                        } else {
                            setStatus("EXPORT " + resp.status + ": " + (resp.message != null ? resp.message : ""));
                            alert("Export failed", (resp.message != null ? resp.message : "Unknown error"));
                            if (downloadBtn != null) downloadBtn.setDisable(false);
                        }
                        exportThenOpenFileId = null;
                        exportThenOpenFilename = null;
                    });
                    handledCorrIds.add(resp.correlationId);
                    pendingExportCorrId = null;
                    return;
                }

                // ------------- DELETE -------------
                if (pendingDeleteCorrId != null && pendingDeleteCorrId.equals(resp.correlationId)) {
                    if ("QUEUED".equalsIgnoreCase(resp.status)) { Platform.runLater(() -> setStatus("DELETE ACK (QUEUED)…")); return; }
                    Platform.runLater(() -> {
                        if ("COMPLETED".equalsIgnoreCase(resp.status)) {
                            setStatus("Deleted.");
                            if (currentFileId != null && resp.fileId != null && currentFileId.equals(resp.fileId)) {
                                currentFileId = null;
                                editorArea.clear();
                            }
                            if (deleteBtn != null) deleteBtn.setDisable(true);
                            try { loadFilesList(null); } catch (Exception ignore) {}
                        } else {
                            setStatus("DELETE " + resp.status + ": " + (resp.message != null ? resp.message : ""));
                            alert("Delete failed", (resp.message != null ? resp.message : "Unknown error"));
                            if (deleteBtn != null) deleteBtn.setDisable(false);
                        }
                    });
                    handledCorrIds.add(resp.correlationId);
                    pendingDeleteCorrId = null;
                    return;
                }

                // Unknown/unsolicited correlation → ignore but mark handled to avoid spam
                handledCorrIds.add(resp.correlationId);

            } catch (Exception e) {
                e.printStackTrace();
                // Re-enable save button on unexpected parsing error to avoid stuck UI
                if (saveBtn != null) {
                    Platform.runLater(() -> saveBtn.setDisable(false));
                }
            }
        };
    }

    // ==========================================================
    // Helpers
    // ==========================================================
    private void append(String line) {
        if (outputArea == null) return;
        Platform.runLater(() -> {
            if (outputArea.getText() == null || outputArea.getText().isBlank()) {
                outputArea.setText(line);
            } else {
                outputArea.appendText("\n" + line);
            }
        });
    }

    private void setStatus(String s) {
        if (statusLabel == null) return;
        Platform.runLater(() -> statusLabel.setText(s));
    }

    private void alert(String title, String msg) {
        Platform.runLater(() -> {
            Alert a = new Alert(Alert.AlertType.INFORMATION);
            a.setTitle(title);
            a.setHeaderText(title);
            a.setContentText(msg);
            a.showAndWait();
        });
    }

    private boolean nameExistsInTable(String filename) {
        if (filesTable == null || filename == null) return false;
        String norm = filename.trim().toLowerCase(Locale.ROOT);
        for (FileMeta fm : filesTable.getItems()) {
            if (fm == null || fm.filename == null) continue;
            if (fm.filename.trim().toLowerCase(Locale.ROOT).equals(norm)) return true;
        }
        return false;
    }

    private void reselectById(Long id) {
        if (id == null || filesTable == null) return;
        for (int i = 0; i < filesTable.getItems().size(); i++) {
            FileMeta fm = filesTable.getItems().get(i);
            if (fm != null && fm.id != null && fm.id.equals(id)) {
                final int idx = i;
                Platform.runLater(() -> {
                    filesTable.getSelectionModel().select(idx);
                    filesTable.scrollTo(idx);
                });
                break;
            }
        }
    }

    private String getAuthTokenFromSession() {
        return (session == null ? null : session.token());
    }

    private static String guessMimeType(String filename) {
        String f = (filename == null) ? "" : filename.toLowerCase(Locale.ROOT);
        if (f.endsWith(".txt"))  return "text/plain";
        if (f.endsWith(".json")) return "application/json";
        if (f.endsWith(".csv"))  return "text/csv";
        if (f.endsWith(".md"))   return "text/markdown";
        if (f.endsWith(".xml"))  return "application/xml";
        return "application/octet-stream";
    }

    // ==========================================================
    // DTOs for MQTT requests/responses and table model
    // ==========================================================
    public static class CreateReq {
        public String correlationId;
        public String action;       // "CREATE"
        public Long ownerId;
        public String user;
        public String fileName;
        public String mimeType;
        public String replyTo;
    }
    public static class ReadReq {
        public String correlationId;
        public String action;       // "READ"
        public Long fileId;
        public String replyTo;
        public Long actorId;        // NEW
    }
    public static class WriteReq {
        public String correlationId;
        public String action;       // "WRITE" or "WRITE_CHUNK"
        public Long fileId;
        public String replyTo;
        public String contentBase64;
        public Long actorId;

        // --- for chunked writes ---
        public Integer chunkIndex;    // 0-based
        public Integer totalChunks;   // > 0
        public Integer chunkSize;     // optional
        public Boolean isFinal;       // true on last chunk
    }
    public static class ExportReq {
        public String correlationId;
        public String action;       // "EXPORT"
        public Long fileId;
        public String replyTo;
        public Long actorId;        // NEW
    }
    public static class DeleteReq {
        public String correlationId;
        public String action;       // "DELETE"
        public Long fileId;
        public Long ownerId;
        public Long actorId;        // NEW (mirrors LB check; owner-only)
        public String replyTo;
    }

    public static class MqttFileResponse {
        public String correlationId;
        public String jobId;
        public String status;           // QUEUED|COMPLETED|FAILED|ERROR
        public String message;
        public Long fileId;
        public String contentBase64;    // for READ
        public String exportPath;       // for EXPORT (optional)
        public String physicalPath;

        public String error;      // optional error text from FP/LB
        public Long sizeBytes;    // authoritative size from FP on WRITE/READ

        public MqttFileResponse() {}
        public MqttFileResponse(String c, String j, String s, String m, Long f) {
            correlationId = c; jobId = j; status = s; message = m; fileId = f;
        }
    }

    /** Matches LB /api/files JSON shape (subset). */
    public static class FileMeta {
        public Long id;
        public Long ownerId;
        public String filename;
        public Long sizeBytes;
        public String contentType;
        public String updatedAt;
    }
}