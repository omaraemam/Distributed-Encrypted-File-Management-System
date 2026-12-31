import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.MqttMessage;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Handles GUI -> LB MQTT requests for file ops, applies auth using actorId,
 * audits request-stage events, publishes LB -> FP jobs, and (optionally)
 * injects artificial delay *only for CREATE* to emulate real-world latency.
 *
 * Supports actions: CREATE, READ, WRITE, EXPORT, DELETE, WRITE_CHUNK
 */
public class GuiFileMqttHandler implements IMqttMessageListener {

    private final MqttClientManager mqtt;
    private final JobSystem jobSystem;          // retained for future use; not used for CREATE now
    private final String defaultReplyTopic;     // should be GUI_FILES_RESPONSE
    private final FileDao fileDao = new FileDao();

    // --------- Per-op lock timeouts (ms) ---------
    private static final long TMO_READ_MS        = 3000;
    private static final long TMO_EXPORT_MS      = 3000;
    private static final long TMO_WRITE_MS       = 5000;
    private static final long TMO_WRITE_CHUNK_MS = 2000;
    private static final long TMO_DELETE_MS      = 8000;

    // --------- Artificial delay config (env-driven) ---------
    // Only CREATE uses delay in this version.
    // LB_DELAY_ENABLED=true|false                    (default false)
    // LB_DELAY_RANGE_MS="30000,90000"                (min,max in ms; default used when enabled and not set)
    private static final boolean DELAY_ENABLED = parseBoolEnv("LB_DELAY_ENABLED", false);
    private static final long[] DELAY_RANGE = parseRangeEnv("LB_DELAY_RANGE_MS", 30_000L, 90_000L);

    public GuiFileMqttHandler(MqttClientManager mqtt, JobSystem jobSystem, String defaultReplyTopic) {
        this.mqtt = mqtt;
               this.jobSystem = jobSystem;
        this.defaultReplyTopic = defaultReplyTopic;
        logDelayConfig();
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) throws Exception {
        String payload = new String(message.getPayload(), StandardCharsets.UTF_8);

        MqttFileRequest req = JsonUtil.fromJson(payload, MqttFileRequest.class);
        if (req == null) {
            System.out.println("[MQTT] Bad request: null json");
            return;
        }

        String action = (req.action == null) ? "" : req.action.trim().toUpperCase(Locale.ROOT);
        String replyTo = (req.replyTo == null || req.replyTo.isBlank()) ? defaultReplyTopic : req.replyTo;

        if ("DELETE".equals(action)) { handleDelete(req, replyTo); return; }
        if ("EXPORT".equals(action) || "gui/files/export".equals(topic)) { handleExport(req, replyTo); return; }
        if ("READ".equals(action)   || "gui/files/read".equals(topic))   { handleRead(req, replyTo);   return; }

        // --- WRITE_CHUNK (chunked writes) ---
        if ("WRITE_CHUNK".equals(action)) { handleWriteChunk(req, replyTo); return; }

        if ("WRITE".equals(action)  || "gui/files/write".equals(topic))   { handleWrite(req, replyTo);  return; }

        // Default → CREATE
        handleCreate(req, replyTo);
    }

    // -------------------- CREATE (DELAY HERE ONLY) --------------------
    private void handleCreate(MqttFileRequest req, String guiReplyTo) {
        String user = (req.user == null) ? "unknown" : req.user;
        String fileName = (req.fileName == null || req.fileName.isBlank()) ? "unnamed.dat" : req.fileName;
        String correlationId = (req.correlationId != null ? req.correlationId : UUID.randomUUID().toString());

        if (req.ownerId == null) { sendNack(guiReplyTo, correlationId, "Missing ownerId (users.id)"); return; }
        long ownerId = req.ownerId;

        try {
            if (!fileDao.userExists(ownerId)) { sendNack(guiReplyTo, correlationId, "ownerId not found: " + ownerId); return; }
        } catch (Exception e) {
            sendNack(guiReplyTo, correlationId, "DB error verifying owner: " + e.getMessage());
            return;
        }

        long fileId;
        try {
            String mimeType = (req.mimeType == null || req.mimeType.isBlank()) ? "application/octet-stream" : req.mimeType;
            fileId = fileDao.createFile(ownerId, fileName, mimeType);
        } catch (Exception ex) {
            String msg = ex.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("already exists")) {
                sendNack(guiReplyTo, correlationId, "A file with that name already exists. Choose a different name.");
            } else {
                sendNack(guiReplyTo, correlationId, "DB error creating file: " + msg);
            }
            return;
        }

        // [AUDIT] request accepted -> FILE_CREATE (actor = ownerId, ip="mqtt")
        Audit.fileOpWithIp(ownerId, "FILE_CREATE", fileId, fileName, true, "stage=requested", "mqtt");

        // Send QUEUED to GUI (consistent UX)
        String jobId = "create-" + UUID.randomUUID();
        MqttFileResponse ack = new MqttFileResponse(correlationId, jobId, "QUEUED", "LB scheduler active", fileId);
        try { mqtt.publish(guiReplyTo, JsonUtil.toJson(ack)); } catch (Exception ignore) {}
        System.out.println("[MQTT] Enqueued CREATE | fileName=" + fileName + " | fileId=" + fileId + " | user=" + user);

        // --- Artificial delay ONLY for CREATE ---
        maybeDelay("CREATE");

        // Publish work directly to FP; reply goes DIRECTLY to GUI
        CreateReq toFp = new CreateReq();
        toFp.correlationId = correlationId;
        toFp.jobId = jobId;
        toFp.action = "CREATE";
        toFp.fileId = fileId;
        toFp.fileName = fileName;
        toFp.replyTo = MqttConfig.GUI_FILES_RESPONSE; // direct FP -> GUI

        // Routing: CREATE isn't chunked; use the global FP topic
        String outTopic = MqttConfig.LB_FILES_CREATE;

        mqtt.publish(outTopic, JsonUtil.toJson(toFp));
        System.out.println("[LB] CREATE -> " + outTopic + " | " + JsonUtil.toJson(toFp));
    }

    // -------------------- DELETE (HARD DELETE) --------------------
    private void handleDelete(MqttFileRequest req, String guiReplyTo) {
        String correlationId = (req.correlationId != null ? req.correlationId : UUID.randomUUID().toString());
        try {
            if (req.fileId == null)  { sendNack(guiReplyTo, correlationId, "DELETE requires fileId"); return; }
            if (req.ownerId == null) { sendNack(guiReplyTo, correlationId, "DELETE requires ownerId"); return; }
            long fileId = req.fileId;
            long ownerId = req.ownerId;

            // --- Permission: DELETE is owner-only ---
            long actorId = (req.actorId != null) ? req.actorId : ownerId; // legacy: assume owner if missing
            if (actorId != ownerId) {
                sendNack(guiReplyTo, correlationId, "forbidden (delete requires owner)");
                return;
            }

            // Validate ownership + fetch name
            FileDao.FileRow row = fileDao.getByIdAndOwner(fileId, ownerId);
            if (row == null) {
                // [AUDIT] deleting already-removed file -> idempotent success (actor=owner)
                Audit.fileOpWithIp(ownerId, "FILE_DELETE", fileId, null, true, "already_missing", "mqtt");
                // Already removed in DB → idempotent completion
                MqttFileResponse done = new MqttFileResponse(correlationId, null, "COMPLETED", "Already deleted", fileId);

                mqtt.publish(guiReplyTo, JsonUtil.toJson(done));
                return;
            }

            // ---- OP LOCK (DELETE) ----
            if (!LockManager.tryLock(fileId, TMO_DELETE_MS)) {
                sendNack(guiReplyTo, correlationId, "busy (another operation is in progress)");
                return;
            }
            try {
                // HARD DELETE in DB
                boolean ok = fileDao.deleteByIdAndOwner(fileId, ownerId);
                if (!ok) {
                    // [AUDIT] race, but treat as success from user's perspective
                    Audit.fileOpWithIp(ownerId, "FILE_DELETE", fileId, row.filename, true, "already_deleted", "mqtt");
                    MqttFileResponse done = new MqttFileResponse(correlationId, null, "COMPLETED", "Already deleted", fileId);
                    mqtt.publish(guiReplyTo, JsonUtil.toJson(done));
                    return;
                }

                // [AUDIT] request accepted -> FILE_DELETE  (actor = owner)
                Audit.fileOpWithIp(ownerId, "FILE_DELETE", fileId, row.filename, true, "stage=requested", "mqtt");

                // Send QUEUED to GUI
                String jobId = "delete-" + UUID.randomUUID();
                MqttFileResponse ack = new MqttFileResponse(correlationId, jobId, "QUEUED", "DELETE queued", fileId);
                mqtt.publish(guiReplyTo, JsonUtil.toJson(ack));

                // Publish work to FP to remove physical chunks/files; reply goes directly to GUI
                DeleteReq toFp = new DeleteReq();
                toFp.correlationId = correlationId;
                toFp.jobId = jobId;
                toFp.action = "DELETE";
                toFp.fileId = fileId;
                toFp.fileName = row.filename;
                toFp.replyTo = MqttConfig.GUI_FILES_RESPONSE; // FP -> GUI directly

                // --- Pass SFTP discovery data so FP can remove remote chunks (router OR planner) ---
                toFp.ownerId = ownerId;
                String[] scan = computeScanTargets();
                String baseDir = computeBaseDir();
                if (scan != null && scan.length > 0 && baseDir != null && !baseDir.isBlank()) {
                    toFp.scanTargets = scan;
                    toFp.sftpBaseDir = baseDir;
                }

                // Routing
                String outTopic;
                if (PartitionRouter.chunkRoutingEnabled()) {
                    String node = PartitionRouter.pickChunkNode(fileId, null);
                    outTopic = (node != null && !node.isBlank())
                            ? PartitionRouter.chunkTopic(node, "delete")
                            : MqttConfig.LB_FILES_DELETE;
                } else {
                    outTopic = MqttConfig.LB_FILES_DELETE;
                }

                mqtt.publish(outTopic, JsonUtil.toJson(toFp));
                System.out.println("[LB] DELETE -> " + outTopic + " | " + JsonUtil.toJson(toFp));
            } finally {
                LockManager.unlock(fileId);
            }
        } catch (Exception e) {
            e.printStackTrace();
            sendNack(guiReplyTo, correlationId, "DELETE error: " + e.getMessage());
        }
    }

    // -------------------- EXPORT --------------------
    private void handleExport(MqttFileRequest req, String guiReplyTo) {
        String correlationId = (req.correlationId != null ? req.correlationId : UUID.randomUUID().toString());
        try {
            if (req.fileId == null) { sendNack(guiReplyTo, correlationId, "EXPORT requires fileId"); return; }
            long fileId = req.fileId;

            FileDao.FileRow row = fileDao.findById(fileId);
            if (row == null || row.filename == null || row.filename.isBlank()) {
                sendNack(guiReplyTo, correlationId, "File not found or filename missing: id=" + fileId); return;
            }

            long actorId = (req.actorId != null) ? req.actorId : row.ownerId; // legacy default
            boolean ownerAccess = (actorId == row.ownerId);

            if (!ownerAccess) {
                Perm p = getSharedPerms(actorId, fileId);
                if (p == null || !p.canRead) {
                    sendNack(guiReplyTo, correlationId, "forbidden (export requires read permission)");
                    return;
                }
            }

            // ---- OP LOCK (EXPORT/Download) ----
            if (!LockManager.tryLock(fileId, TMO_EXPORT_MS)) {
                sendNack(guiReplyTo, correlationId, "busy (another operation is in progress)");
                return;
            }
            try {
                String accessLabel = ownerAccess ? "owner" : "shared";

                // [AUDIT] request accepted -> FILE_EXPORT (actor = actual actor)
                Audit.fileOpWithIp(actorId, "FILE_EXPORT", fileId, row.filename, true, "stage=requested;access=" + accessLabel, "mqtt");

                String jobId = "export-" + UUID.randomUUID();
                MqttFileResponse ack = new MqttFileResponse(correlationId, jobId, "QUEUED", "EXPORT queued", fileId);
                mqtt.publish(guiReplyTo, JsonUtil.toJson(ack));

                // Keep ExportReq to avoid breaking FP, but extend with SFTP hints (conditionally).
                ExportReq toFp = new ExportReq();
                toFp.correlationId = correlationId;
                toFp.jobId = jobId;
                toFp.action = "EXPORT";
                toFp.fileId = fileId;
                toFp.fileName = row.filename;
                toFp.replyTo = MqttConfig.GUI_FILES_RESPONSE; // direct FP -> GUI

                // --- SFTP discovery hints (only if likely chunked) ---
                Long sizeBytes = extractSizeBytes(row);
                int chunkSize = chunkSize();
                boolean likelyChunked = (sizeBytes == null) || (sizeBytes >= chunkSize);

                toFp.ownerId = row.ownerId;
                if (likelyChunked) {
                    String[] scan = computeScanTargets();
                    String baseDir = computeBaseDir();
                    if (scan != null && scan.length > 0 && baseDir != null && !baseDir.isBlank()) {
                        toFp.scanTargets = scan;
                        toFp.sftpBaseDir = baseDir;
                    }
                }

                // Routing: prefer direct FP topic
                String outTopic = MqttConfig.LB_FILES_EXPORT;

                mqtt.publish(outTopic, JsonUtil.toJson(toFp));
                System.out.println("[LB] EXPORT -> " + outTopic + " | " + JsonUtil.toJson(toFp));
            } finally {
                LockManager.unlock(fileId);
            }
        } catch (Exception e) {
            e.printStackTrace();
            sendNack(guiReplyTo, correlationId, "EXPORT error: " + e.getMessage());
        }
    }

    // -------------------- READ --------------------
    private void handleRead(MqttFileRequest req, String guiReplyTo) {
        String correlationId = (req.correlationId != null ? req.correlationId : UUID.randomUUID().toString());
        try {
            if (req.fileId == null) { sendNack(guiReplyTo, correlationId, "READ requires fileId"); return; }
            long fileId = req.fileId;

            FileDao.FileRow row = fileDao.findById(fileId);
            if (row == null || row.filename == null || row.filename.isBlank()) {
                sendNack(guiReplyTo, correlationId, "File not found or filename missing: id=" + fileId); return;
            }

            long actorId = (req.actorId != null) ? req.actorId : row.ownerId; // legacy default
            boolean ownerAccess = (actorId == row.ownerId);

            if (!ownerAccess) {
                Perm p = getSharedPerms(actorId, fileId);
                if (p == null || !p.canRead) {
                    sendNack(guiReplyTo, correlationId, "forbidden (read requires read permission)");
                    return;
                }
            }

            // ---- OP LOCK (READ/Download) ----
            if (!LockManager.tryLock(fileId, TMO_READ_MS)) {
                sendNack(guiReplyTo, correlationId, "busy (another operation is in progress)");
                return;
            }
            try {
                String jobId = "read-" + UUID.randomUUID();
                MqttFileResponse ack = new MqttFileResponse(correlationId, jobId, "QUEUED", "READ queued", fileId);
                mqtt.publish(guiReplyTo, JsonUtil.toJson(ack));

                RWReq toFp = new RWReq();
                toFp.correlationId = correlationId;
                toFp.jobId = jobId;
                toFp.action = "READ";
                toFp.fileId = fileId;
                toFp.fileName = row.filename;
                toFp.replyTo = MqttConfig.GUI_FILES_RESPONSE; // direct FP -> GUI

                // --- SFTP read-assembly hints (only if likely chunked) ---
                Long sizeBytes = extractSizeBytes(row);
                int chunkSize = chunkSize();
                boolean likelyChunked = (sizeBytes == null) || (sizeBytes >= chunkSize);

                toFp.ownerId = row.ownerId; // critical: file OWNER, not the actor
                if (likelyChunked) {
                    String[] scan = computeScanTargets();
                    String baseDir = computeBaseDir();
                    if (scan != null && scan.length > 0 && baseDir != null && !baseDir.isBlank()) {
                        toFp.scanTargets = scan;
                        toFp.sftpBaseDir = baseDir;
                    }
                }

                //  READ must go to the authoritative FP topic
                String outTopic = MqttConfig.LB_FILES_READ;

                mqtt.publish(outTopic, JsonUtil.toJson(toFp));
                System.out.println("[LB] READ -> " + outTopic + " | " + JsonUtil.toJson(toFp));
            } finally {
                LockManager.unlock(fileId);
            }
        } catch (Exception e) {
            e.printStackTrace();
            sendNack(guiReplyTo, correlationId, "READ error: " + e.getMessage());
        }
    }

    // -------------------- WRITE (whole-buffer) --------------------
    private void handleWrite(MqttFileRequest req, String guiReplyTo) {
        String correlationId = (req.correlationId != null ? req.correlationId : UUID.randomUUID().toString());
        try {
            if (req.fileId == null) { sendNack(guiReplyTo, correlationId, "WRITE requires fileId"); return; }

            // ACCEPT empty-string base64 (0-byte write). Reject only null.
            if (req.contentBase64 == null) {
                sendNack(guiReplyTo, correlationId, "WRITE requires contentBase64 (null)");
                return;
            }
            long fileId = req.fileId;

            FileDao.FileRow row = fileDao.findById(fileId);
            if (row == null || row.filename == null || row.filename.isBlank()) {
                sendNack(guiReplyTo, correlationId, "File not found or filename missing: id=" + fileId); return;
            }

            long actorId = (req.actorId != null) ? req.actorId : row.ownerId; // legacy default
            boolean ownerAccess = (actorId == row.ownerId);

            if (!ownerAccess) {
                Perm p = getSharedPerms(actorId, fileId);
                if (p == null || !p.canWrite) {
                    sendNack(guiReplyTo, correlationId, "forbidden (write requires write permission)");
                    return;
                }
            }

            // ---- OP LOCK (WRITE) ----
            if (!LockManager.tryLock(fileId, TMO_WRITE_MS)) {
                sendNack(guiReplyTo, correlationId, "busy (another operation is in progress)");
                return;
            }
            try {
                String accessLabel = ownerAccess ? "owner" : "shared";

                // [AUDIT] request accepted -> FILE_WRITE (actor = actual actor)
                Audit.fileOpWithIp(actorId, "FILE_WRITE", fileId, row.filename, true, "stage=requested;access=" + accessLabel, "mqtt");

                String jobId = "write-" + UUID.randomUUID();
                MqttFileResponse ack = new MqttFileResponse(correlationId, jobId, "QUEUED", "WRITE queued", fileId);
                mqtt.publish(guiReplyTo, JsonUtil.toJson(ack));

                // Debug: zero-byte hint
                if (req.contentBase64.isEmpty()) {
                    System.out.println("[LB] WRITE zero-byte payload | fileId=" + fileId);
                }

                RWReq toFp = new RWReq();
                toFp.correlationId = correlationId;
                toFp.jobId = jobId;
                toFp.action = "WRITE";
                toFp.fileId = fileId;
                toFp.fileName = row.filename;
                toFp.replyTo = MqttConfig.GUI_FILES_RESPONSE; // direct FP -> GUI
                toFp.contentBase64 = req.contentBase64;
                toFp.ownerId = row.ownerId;

                // Routing (whole-file write isn't chunked; keep existing path).
                String outTopic;
                if (PartitionRouter.chunkRoutingEnabled()) {
                    String node = PartitionRouter.pickChunkNode(fileId, null);
                    outTopic = (node != null && !node.isBlank())
                            ? PartitionRouter.chunkTopic(node, "write")
                            : MqttConfig.LB_FILES_WRITE;
                } else {
                    outTopic = MqttConfig.LB_FILES_WRITE;
                }

                mqtt.publish(outTopic, JsonUtil.toJson(toFp));
                System.out.println("[LB] WRITE -> " + outTopic + " | " + JsonUtil.toJson(toFp));
            } finally {
                LockManager.unlock(fileId);
            }
        } catch (Exception e) {
            e.printStackTrace();
            sendNack(guiReplyTo, correlationId, "WRITE error: " + e.getMessage());
        }
    }

    // -------------------- WRITE_CHUNK (routing-ready + SFTP placement) --------------------
    private void handleWriteChunk(MqttFileRequest req, String guiReplyTo) {
        String correlationId = (req.correlationId != null ? req.correlationId : UUID.randomUUID().toString());
        try {
            if (req.fileId == null)                { sendNack(guiReplyTo, correlationId, "WRITE_CHUNK requires fileId"); return; }
            // ACCEPT empty-string base64 (0-byte chunk). Reject only null.
            if (req.contentBase64 == null) {
                sendNack(guiReplyTo, correlationId, "WRITE_CHUNK requires contentBase64 (null)");
                return;
            }
            if (req.chunkIndex == null || req.totalChunks == null) {
                sendNack(guiReplyTo, correlationId, "WRITE_CHUNK requires chunkIndex and totalChunks");
                return;
            }
            if (req.chunkIndex < 0 || req.totalChunks <= 0 || req.chunkIndex >= req.totalChunks) {
                sendNack(guiReplyTo, correlationId, "Invalid chunk range (chunkIndex/totalChunks)");
                return;
            }

            long fileId = req.fileId;

            FileDao.FileRow row = fileDao.findById(fileId);
            if (row == null || row.filename == null || row.filename.isBlank()) {
                sendNack(guiReplyTo, correlationId, "File not found or filename missing: id=" + fileId);
                return;
            }

            long actorId = (req.actorId != null) ? req.actorId : row.ownerId; // legacy default
            boolean ownerAccess = (actorId == row.ownerId);

            if (!ownerAccess) {
                Perm p = getSharedPerms(actorId, fileId);
                if (p == null || !p.canWrite) {
                    sendNack(guiReplyTo, correlationId, "forbidden (write requires write permission)");
                    return;
                }
            }

            // ---- OP LOCK (WRITE_CHUNK per chunk) ----
            if (!LockManager.tryLock(fileId, TMO_WRITE_CHUNK_MS)) {
                sendNack(guiReplyTo, correlationId, "busy (another operation is in progress)");
                return;
            }
            try {
                String accessLabel = ownerAccess ? "owner" : "shared";
                String details = "stage=requested;access=" + accessLabel
                        + ";chunkIndex=" + req.chunkIndex
                        + ";totalChunks=" + req.totalChunks
                        + (req.isFinal != null && req.isFinal ? ";isFinal=true" : "");

                // [AUDIT] request accepted -> FILE_WRITE (actor = actual actor; details include chunk info)
                Audit.fileOpWithIp(actorId, "FILE_WRITE", fileId, row.filename, true, details, "mqtt");

                String jobId = "writechunk-" + UUID.randomUUID();
                MqttFileResponse ack = new MqttFileResponse(correlationId, jobId, "QUEUED", "WRITE_CHUNK queued", fileId);
                mqtt.publish(guiReplyTo, JsonUtil.toJson(ack));

                // Debug: zero-byte hint
                if (req.contentBase64.isEmpty()) {
                    System.out.println("[LB] WRITE_CHUNK zero-byte payload | fileId=" + fileId +
                            " | idx=" + req.chunkIndex + "/" + (req.totalChunks - 1));
                }

                // LB -> FP request with chunk metadata
                RWReq toFp = new RWReq();
                toFp.correlationId = correlationId;
                toFp.jobId = jobId;
                toFp.action = "WRITE_CHUNK";
                toFp.fileId = fileId;
                toFp.fileName = row.filename;
                toFp.replyTo = MqttConfig.GUI_FILES_RESPONSE; // direct FP -> GUI
                toFp.contentBase64 = req.contentBase64;
                toFp.chunkIndex = req.chunkIndex;
                toFp.totalChunks = req.totalChunks;
                toFp.chunkSize = req.chunkSize;   // optional hint
                toFp.isFinal = req.isFinal;       // optional flag

                // --- Decide SFTP hints + placement regardless of SftpPlanner, using router or env defaults ---
                String[] scan = computeScanTargets();
                String baseDir = computeBaseDir();
                if (scan != null && scan.length > 0 && baseDir != null && !baseDir.isBlank()) {
                    toFp.ownerId     = row.ownerId;
                    toFp.scanTargets = scan;
                    toFp.sftpBaseDir = baseDir;

                    // choose node: router if enabled; else deterministic parity
                    String node = (PartitionRouter.chunkRoutingEnabled())
                            ? PartitionRouter.pickChunkNode(fileId, req.chunkIndex)
                            : ((req.chunkIndex % 2 == 0) ? "c2" : "c3");

                    if (node == null || node.isBlank()) node = (req.chunkIndex % 2 == 0) ? "c2" : "c3";

                    String host = "c2".equalsIgnoreCase(node) ? "file-storage-1" : "file-storage-2";
                    Integer port = 22;
                    String user = System.getenv("SFTP_USER");
                    if (user == null || user.isBlank()) user = "ntu-user";

                    String relPath = "u" + row.ownerId + "/f" + fileId + "/" + req.chunkIndex + ".part";
                    RWReq.Placement pp = new RWReq.Placement();
                    pp.chunkIndex = req.chunkIndex;
                    pp.host = host;
                    pp.port = port;
                    pp.user = user;
                    pp.relPath = relPath;
                    toFp.placements = new RWReq.Placement[]{ pp };

                    // ROUTE to per-node topic when router is enabled; otherwise global topic is fine
                    String outTopic = PartitionRouter.chunkRoutingEnabled()
                            ? PartitionRouter.chunkTopic(node, "write")
                            : MqttConfig.LB_FILES_WRITE;

                    mqtt.publish(outTopic, JsonUtil.toJson(toFp));
                    System.out.println("[LB] WRITE_CHUNK -> " + outTopic + " | " + JsonUtil.toJson(toFp));
                } else {
                    // No SFTP hints available -> fallback global (local vault path on FP)
                    String outTopic = MqttConfig.LB_FILES_WRITE;
                    mqtt.publish(outTopic, JsonUtil.toJson(toFp));
                    System.out.println("[LB] WRITE_CHUNK -> " + outTopic + " | " + JsonUtil.toJson(toFp));
                }
            } finally {
                LockManager.unlock(fileId);
            }
        } catch (Exception e) {
            e.printStackTrace();
            sendNack(guiReplyTo, correlationId, "WRITE_CHUNK error: " + e.getMessage());
        }
    }

    private void sendNack(String replyTo, String correlationId, String error) {
        try {
            MqttFileResponse nack = new MqttFileResponse(correlationId, null, "ERROR", error, null);
            mqtt.publish(replyTo, JsonUtil.toJson(nack));
        } catch (Exception ex) {
            System.err.println("[LB] Failed to send NACK: " + ex.getMessage());
        }
    }

    // ======== Minimal shared-perms helper ========
    private static class Perm {
        final boolean canRead;
        final boolean canWrite;
        Perm(boolean r, boolean w) { this.canRead = r; this.canWrite = w; }
    }
    private Perm getSharedPerms(long actorId, long fileId) {
        try (Connection c = Db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT can_read, can_write FROM shares WHERE file_id=? AND shared_with_user_id=?")) {
            ps.setLong(1, fileId);
            ps.setLong(2, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return new Perm(rs.getBoolean(1), rs.getBoolean(2));
                return null;
            }
        } catch (Exception e) {
            e.printStackTrace();
            return null; // fail closed (no access)
        }
    }

    // ============================ DTOs ============================
    public static class MqttFileRequest {
        public String correlationId;
        public String action;         // CREATE | EXPORT | READ | WRITE | DELETE | WRITE_CHUNK
        public Long ownerId;          // for CREATE + DELETE
        public String user;
        public String fileName;
        public String mimeType;
        public String replyTo;
        public Long fileId;           // for EXPORT/READ/WRITE/DELETE/WRITE_CHUNK
        public String contentBase64;  // for WRITE / WRITE_CHUNK
        public Long actorId;          // who is performing the action (required for shared access)

        // --- For WRITE_CHUNK ---
        public Integer chunkIndex;    // 0-based
        public Integer totalChunks;   // > 0
        public Integer chunkSize;     // optional hint
        public Boolean isFinal;       // optional (true on last chunk)
    }

    public static class MqttFileResponse {
        public String correlationId, jobId, status, message;
        public Long fileId;
        public String contentBase64;  // for READ
        public String exportPath;     // for EXPORT
        public String physicalPath;   // optional (create/write/delete)
        public MqttFileResponse() {}
        public MqttFileResponse(String c, String j, String s, String m, Long f) {
            correlationId=c; jobId=j; status=s; message=m; fileId=f;
        }
    }

    static class CreateReq {
        public String correlationId, jobId, action, fileName, replyTo;
        public Long fileId;
    }

    static class ExportReq {
        public String correlationId, jobId, action, fileName, replyTo;
        public Long fileId;

        // NEW: SFTP discovery data (optional, backward compatible)
        public Long   ownerId;
        public String[] scanTargets;
        public String   sftpBaseDir;
    }

    // LB -> FP (READ/WRITE/WRITE_CHUNK share this DTO)
    static class RWReq {
        public String correlationId, jobId, action, fileName, replyTo, contentBase64;
        public Long fileId;

        public String partitionId;  // optional: chosen node id (e.g., "c1","c2",...)

        // NEW: for SFTP-based chunking/reading
        public Long ownerId;             // needed to compute relPath deterministically
        public Placement[] placements;   // for WRITE_CHUNK of THIS chunk
        public String[]    scanTargets;  // for READ/EXPORT discovery (host:port)
        public String      sftpBaseDir;  // usually "/data/files"

        // --- For WRITE_CHUNK ---
        public Integer chunkIndex;
        public Integer totalChunks;
        public Integer chunkSize;
        public Boolean isFinal;

        static class Placement {
            public Integer chunkIndex;
            public String host;
            public Integer port;
            public String user;
            public String relPath; // "u<ownerId>/f<fileId>/<chunkIndex>.part"
        }
    }

    static class DeleteReq {
        public String correlationId, jobId, action, fileName, replyTo;
        public Long fileId;

        // NEW: SFTP delete discovery data (optional, backward compatible)
        public Long ownerId;
        public String[] scanTargets;
        public String   sftpBaseDir;
    }

    // ============================ Helpers (SFTP hints, sizeBytes, chunk size) ============================
    private static String[] computeScanTargets() {
        try {
            if (SftpPlanner.enabled()) {
                return SftpPlanner.scanTargets();
            }
        } catch (Throwable ignore) {
            // keep going to fallbacks
        }
        if (PartitionRouter.chunkRoutingEnabled()) {
            String env = System.getenv("CHUNK_SCAN_TARGETS");
            if (env != null && !env.isBlank()) {
                return splitComma(env);
            }
            // default guess for your compose names
            return new String[]{"file-storage-1:22","file-storage-2:22"};
        }
        return null;
    }

    private static String computeBaseDir() {
        try {
            if (SftpPlanner.enabled()) {
                String b = SftpPlanner.baseDir();
                if (b != null && !b.isBlank()) return b;
            }
        } catch (Throwable ignore) { }
        String env = System.getenv("SFTP_BASE_DIR");
        return (env == null || env.isBlank()) ? "/data/files" : env.trim();
    }

    private static String[] splitComma(String s) {
        String[] parts = s.split(",");
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out.toArray(new String[0]);
    }

    private static Long extractSizeBytes(Object fileRow) {
        if (fileRow == null) return null;
        try {
            java.lang.reflect.Field f = fileRow.getClass().getDeclaredField("sizeBytes");
            f.setAccessible(true);
            Object v = f.get(fileRow);
            if (v instanceof Long) return (Long) v;
            if (v instanceof Number) return ((Number) v).longValue();
        } catch (Exception ignore) {
            // No field or inaccessible -> unknown
        }
        return null;
    }

    private static int chunkSize() {
        try {
            String v = System.getenv("CHUNK_SIZE");
            if (v != null && !v.isBlank()) {
                int n = Integer.parseInt(v.trim());
                if (n > 0) return n;
            }
        } catch (Exception ignore) { /* fall through */ }
        return 4 * 1024; // 4KB default
    }

    // ============================ Artificial Delay Helpers ============================

    private static boolean parseBoolEnv(String key, boolean defVal) {
        try {
            String v = System.getenv(key);
            if (v == null) return defVal;
            v = v.trim().toLowerCase(Locale.ROOT);
            return v.equals("1") || v.equals("true") || v.equals("yes");
        } catch (Exception ignore) { return defVal; }
    }

    private static long[] parseRangeEnv(String key, long defMin, long defMax) {
        try {
            String v = System.getenv(key);
            if (v == null || v.isBlank()) return new long[]{defMin, defMax};
            String[] parts = v.split(",", 2);
            long min = Long.parseLong(parts[0].trim());
            long max = (parts.length > 1) ? Long.parseLong(parts[1].trim()) : min;
            if (min < 0) min = 0;
            if (max < min) max = min;
            return new long[]{min, max};
        } catch (Exception e) {
            return new long[]{defMin, defMax};
        }
    }

    private static void logDelayConfig() {
        if (!DELAY_ENABLED) {
            System.out.println("[LB][DELAY] Disabled (set LB_DELAY_ENABLED=true to enable CREATE delay).");
            return;
        }
        System.out.println("[LB][DELAY] ENABLED (CREATE only) | range=" + DELAY_RANGE[0] + "..." + DELAY_RANGE[1] + " ms");
    }

    /** Inject a random delay between [min,max] for CREATE only when enabled. */
    private static void maybeDelay(String action) {
        if (!DELAY_ENABLED) return;
        if (!"CREATE".equalsIgnoreCase(action)) return; // only CREATE is delayed

        long min = Math.max(0, DELAY_RANGE[0]);
        long max = Math.max(min, DELAY_RANGE[1]);
        long dur = (max == min) ? min : (min + ThreadLocalRandom.current().nextLong(max - min + 1));
        if (dur <= 0) return;

        System.out.println("[LB][DELAY] action=CREATE sleeping " + dur + " ms");
        try {
            Thread.sleep(dur);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            System.out.println("[LB][DELAY] interrupted for CREATE");
        }
    }
}