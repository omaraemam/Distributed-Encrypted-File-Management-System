import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public class App {
    public static void main(String[] args) throws Exception {
        String cid = "partitioner-" + UUID.randomUUID();
        MqttClientManager mqtt = new MqttClientManager(MqttConfig.BROKER_HOST, MqttConfig.BROKER_PORT, cid);
        mqtt.connect();

        PartitionerWorker worker = new PartitionerWorker();

        // Node identity for optional per-node chunk routing
        final String nodeId = MqttConfig.NODE_ID;
        final boolean hasNodeId = (nodeId != null && !nodeId.isBlank());
        final String perNodePrefix = hasNodeId ? ("lb/chunks/" + nodeId + "/files/") : null;

        // Treat NODE_ID=c1 as the primary node (handles global lb/files/* topics)
        // If you prefer an explicit ROLE env, you can switch this to MqttConfig.ROLE equals "primary".
        final boolean isPrimary = "c1".equals(nodeId);

        // Simple consistent log method
        java.util.function.BiConsumer<String,String> logRx = (op, payload) ->
                System.out.println("[PARTITIONER] " + op + " received | " + payload);

        // ============================================================
        // CREATE
        // ============================================================
        IMqttMessageListener onCreate = (t, m) -> {
            String payload = new String(m.getPayload(), StandardCharsets.UTF_8);
            logRx.accept("CREATE (" + t + ")", payload);

            PartitionerCreateReq req = null;
            try { req = JsonUtil.fromJson(payload, PartitionerCreateReq.class); } catch (Exception ignore) {}

            // DEFAULT REPLY NOW GOES TO GUI (safer if LB forgets to set it)
            String reply = (req != null && req.replyTo != null && !req.replyTo.isBlank())
                    ? req.replyTo : MqttConfig.GUI_FILES_RESPONSE;

            PartitionerCreateResp resp;
            try {
                resp = worker.create(req);
            } catch (Exception e) {
                resp = PartitionerCreateResp.err(
                        req != null ? req.correlationId : null,
                        req != null ? req.jobId        : null,
                        req != null ? req.fileId       : null,
                        e.getMessage()
                );
            }
            mqtt.publish(reply, JsonUtil.toJson(resp));
        };
        // Global topic -> primary only
        if (isPrimary) mqtt.subscribe(MqttConfig.LB_FILES_CREATE, onCreate);
        // Per-node topic -> this node
        if (hasNodeId) mqtt.subscribe(perNodePrefix + "create", onCreate);

        // ============================================================
        // EXPORT
        // ============================================================
        IMqttMessageListener onExport = (t, m) -> {
            String payload = new String(m.getPayload(), StandardCharsets.UTF_8);
            logRx.accept("EXPORT (" + t + ")", payload);

            PartitionerRWReq req = null;
            try { req = JsonUtil.fromJson(payload, PartitionerRWReq.class); } catch (Exception ignore) {}

            String reply = (req != null && req.replyTo != null && !req.replyTo.isBlank())
                    ? req.replyTo : MqttConfig.GUI_FILES_RESPONSE;

            PartitionerRWResp resp;
            try {
                resp = worker.export(req);
            } catch (Exception e) {
                resp = PartitionerRWResp.err(
                        req != null ? req.correlationId : null,
                        req != null ? req.jobId        : null,
                        req != null ? req.fileId       : null,
                        e.getMessage()
                );
            }
            mqtt.publish(reply, JsonUtil.toJson(resp));
        };
        if (isPrimary) mqtt.subscribe(MqttConfig.LB_FILES_EXPORT, onExport);
        if (hasNodeId) mqtt.subscribe(perNodePrefix + "export", onExport);

        // ============================================================
        // READ
        // ============================================================
        IMqttMessageListener onRead = (t, m) -> {
            String payload = new String(m.getPayload(), StandardCharsets.UTF_8);
            logRx.accept("READ (" + t + ")", payload);

            PartitionerRWReq req = null;
            try { req = JsonUtil.fromJson(payload, PartitionerRWReq.class); } catch (Exception ignore) {}

            String reply = (req != null && req.replyTo != null && !req.replyTo.isBlank())
                    ? req.replyTo : MqttConfig.GUI_FILES_RESPONSE;

            PartitionerRWResp resp;
            try {
                resp = worker.read(req);
            } catch (Exception e) {
                resp = PartitionerRWResp.err(
                        req != null ? req.correlationId : null,
                        req != null ? req.jobId        : null,
                        req != null ? req.fileId       : null,
                        e.getMessage()
                );
            }
            mqtt.publish(reply, JsonUtil.toJson(resp));
        };
        if (isPrimary) mqtt.subscribe(MqttConfig.LB_FILES_READ, onRead);
        if (hasNodeId) mqtt.subscribe(perNodePrefix + "read", onRead);

        // ============================================================
        // WRITE / WRITE_CHUNK
        // ============================================================
        IMqttMessageListener onWriteAny = (t, m) -> {
            String payload = new String(m.getPayload(), StandardCharsets.UTF_8);
            logRx.accept("WRITE* (" + t + ")", payload);

            PartitionerRWReq req = null;
            try { req = JsonUtil.fromJson(payload, PartitionerRWReq.class); } catch (Exception ignore) {}

            String reply = (req != null && req.replyTo != null && !req.replyTo.isBlank())
                    ? req.replyTo : MqttConfig.GUI_FILES_RESPONSE;

            PartitionerRWResp resp;
            try {
                String action = (req != null && req.action != null)
                        ? req.action.trim().toUpperCase()
                        : "WRITE";

                if ("WRITE_CHUNK".equals(action)) {
                    resp = worker.writeChunk(req);
                } else {
                    resp = worker.write(req);
                }
            } catch (Exception e) {
                resp = PartitionerRWResp.err(
                        req != null ? req.correlationId : null,
                        req != null ? req.jobId        : null,
                        req != null ? req.fileId       : null,
                        e.getMessage()
                );
            }
            mqtt.publish(reply, JsonUtil.toJson(resp));
        };
        if (isPrimary) mqtt.subscribe(MqttConfig.LB_FILES_WRITE, onWriteAny);
        if (hasNodeId) mqtt.subscribe(perNodePrefix + "write", onWriteAny);

        // ============================================================
        // DELETE
        // ============================================================
        IMqttMessageListener onDelete = (t, m) -> {
            String payload = new String(m.getPayload(), StandardCharsets.UTF_8);
            logRx.accept("DELETE (" + t + ")", payload);

            PartitionerWorker.PartitionerDeleteReq req = null;
            try { req = JsonUtil.fromJson(payload, PartitionerWorker.PartitionerDeleteReq.class); } catch (Exception ignore) {}

            String reply = (req != null && req.replyTo != null && !req.replyTo.isBlank())
                    ? req.replyTo : MqttConfig.GUI_FILES_RESPONSE;

            PartitionerWorker.PartitionerDeleteResp resp;
            try {
                resp = worker.delete(req);
            } catch (Exception e) {
                resp = PartitionerWorker.PartitionerDeleteResp.err(
                        req != null ? req.correlationId : null,
                        req != null ? req.jobId        : null,
                        req != null ? req.fileId       : null,
                        e.getMessage()
                );
            }
            mqtt.publish(reply, JsonUtil.toJson(resp));
        };
        if (isPrimary) mqtt.subscribe(MqttConfig.LB_FILES_DELETE, onDelete);
        if (hasNodeId) mqtt.subscribe(perNodePrefix + "delete", onDelete);

        // ============================================================
        // BOOT SUMMARY
        // ============================================================
        System.out.println("[PARTITIONER] Ready. mode=" + MqttConfig.MODE
                + " node=" + MqttConfig.NODE_ID
                + " base=" + MqttConfig.BASE_DIR
                + " export=" + MqttConfig.EXPORT_DIR
                + " chunkSize=" + MqttConfig.CHUNK_SIZE
                + " stubSize=" + MqttConfig.STUB_SIZE);

        if (!hasNodeId) {
            System.out.println("[PARTITIONER] NODE_ID not set/blank -> per-node chunk subscriptions DISABLED.");
        } else {
            System.out.println("[PARTITIONER] Subscribed to per-node prefix: " + perNodePrefix + "*");
        }

        // Keep alive forever
        Thread.currentThread().join();
    }
}