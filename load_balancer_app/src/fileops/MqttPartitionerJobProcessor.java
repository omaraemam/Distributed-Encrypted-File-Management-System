import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.MqttMessage;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class MqttPartitionerJobProcessor implements JobProcessor {
    private final MqttClientManager mqtt;

    /** correlationId -> future(jsonResponse) */
    private final Map<String, CompletableFuture<String>> waiters = new ConcurrentHashMap<>();

    /** subscribe-once guard */
    private volatile boolean subscribed = false;

    /** How long to wait for the partitioner's response (seconds) */
    private final long responseTimeoutSec =
            Long.parseLong(System.getenv().getOrDefault("LB_PART_RESP_TIMEOUT", "15"));

    public MqttPartitionerJobProcessor(MqttClientManager mqtt) {
        this.mqtt = mqtt;
        // Eager subscribe for clearer logs; keep ensureSubscribed() as safety.
        try {
            this.mqtt.subscribe(MqttConfig.LB_FILES_RESPONSE, responseListener());
            this.subscribed = true;
            System.out.println("[LB] Subscribed to " + MqttConfig.LB_FILES_RESPONSE + " (eager)");
        } catch (Exception e) {
            System.err.println("[LB] Eager subscribe failed: " + e.getMessage());
        }
    }

    private void ensureSubscribed() throws Exception {
        if (!subscribed) {
            synchronized (this) {
                if (!subscribed) {
                    mqtt.subscribe(MqttConfig.LB_FILES_RESPONSE, responseListener());
                    subscribed = true;
                    System.out.println("[LB] Subscribed to " + MqttConfig.LB_FILES_RESPONSE);
                }
            }
        }
    }

    @Override
    public JobResult process(Job job) throws Exception {
        ensureSubscribed();

        // CREATE is now direct-to-FP from the handler; skip here to avoid duplicate/bogus finals.
        if (job.type == JobType.CREATE) {
            System.out.println("[LB] JobProcessor: CREATE is direct-to-FP now; skipping processor for jobId=" + job.jobId);
            return new JobResult(true, "CREATE routed directly");
        }

        // Map jobId -> fileId might be needed for other types; keep here for completeness
        Long fileId = FileJobRegistry.get(job.jobId);

        // Build request for the partitioner (generic)
        PartitionerReq req = new PartitionerReq();
        req.correlationId = job.correlationId; // GUI ↔ LB correlation
        req.jobId         = job.jobId;
        req.action        = job.type.name();   // e.g., "READ","WRITE","DELETE","EXPORT"
        req.fileId        = fileId;
        req.fileName      = job.fileName;
        req.replyTo       = MqttConfig.LB_FILES_RESPONSE;   // legacy path if needed

        String json = JsonUtil.toJson(req);

        // Await response keyed by correlationId (fallback to jobId if needed)
        String waiterKey = (req.correlationId != null && !req.correlationId.isBlank())
                ? req.correlationId
                : req.jobId;

        CompletableFuture<String> fut = new CompletableFuture<>();
        waiters.put(waiterKey, fut);

        // Publish work to appropriate topic based on action
        String topic = pickTopic(req.action);
        mqtt.publish(topic, json);
        System.out.println("[LB] Published work to partitioner: " + json);

        String respJson = null;
        try {
            respJson = fut.get(responseTimeoutSec, TimeUnit.SECONDS);
        } finally {
            waiters.remove(waiterKey);
        }

        // Parse partitioner response
        PartitionerResp resp = JsonUtil.fromJson(respJson, PartitionerResp.class);
        if (resp == null) {
            throw new IllegalStateException("Null response from partitioner");
        }

        // Forward to GUI in your existing contract
        String msg    = (resp.message != null ? resp.message : resp.error);
        String status = (resp.status  != null ? resp.status  : "FAILED");

        MqttFileResponse guiMsg = new MqttFileResponse(
                job.correlationId,
                job.jobId,
                status,    // COMPLETED or FAILED
                msg,
                resp.fileId
        );
        mqtt.publish(job.replyTopic, JsonUtil.toJson(guiMsg));

        // Cleanup jobId -> fileId map to avoid growth
        if (fileId != null) {
            FileJobRegistry.remove(job.jobId);
        }

        boolean ok = "COMPLETED".equalsIgnoreCase(status);
        return new JobResult(ok, ok ? msg : ("FAILED: " + msg));
    }

    private String pickTopic(String action) {
        if (action == null) return MqttConfig.LB_FILES_READ;
        switch (action) {
            case "READ":        return MqttConfig.LB_FILES_READ;
            case "WRITE":       return MqttConfig.LB_FILES_WRITE;
            case "DELETE":      return MqttConfig.LB_FILES_DELETE;
            case "EXPORT":      return MqttConfig.LB_FILES_EXPORT;
            // CREATE is handled directly in the handler; this is a safe fallback
            case "CREATE":      return MqttConfig.LB_FILES_CREATE;
            default:            return MqttConfig.LB_FILES_READ;
        }
    }

    private IMqttMessageListener responseListener() {
        return (String topic, MqttMessage message) -> {
            String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
            try {
                PartitionerResp resp = JsonUtil.fromJson(payload, PartitionerResp.class);
                if (resp == null) return;

                String key = (resp.correlationId != null && !resp.correlationId.isBlank())
                        ? resp.correlationId
                        : resp.jobId;

                if (key == null || key.isBlank()) return;

                CompletableFuture<String> fut = waiters.get(key);
                if (fut != null && !fut.isDone()) {
                    fut.complete(payload);
                }
            } catch (Exception ignore) {
                // swallow parse errors to avoid breaking the callback thread
            }
        };
    }

    // Lightweight DTOs to avoid cross-module imports
    static class PartitionerReq {
        public String correlationId;
        public String jobId;
        public String action;
        public Long   fileId;
        public String fileName;
        public String replyTo;
    }
    static class PartitionerResp {
        public String correlationId;
        public String jobId;
        public String status;
        public String message;
        public Long   fileId;
        public String error;
        public String physicalPath;
        public Long   sizeBytes;        
        public String partitionId;
        public String storagePath;
        public String checksumSha256;

    }
}