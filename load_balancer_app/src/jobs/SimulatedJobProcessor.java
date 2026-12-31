import java.nio.charset.StandardCharsets;

/**
 * Simulated worker to demonstrate scheduling and end-to-end flow.
 * It now also includes the reserved DB fileId in the COMPLETED message by
 * reading it from FileJobRegistry (populated in GuiFileMqttHandler).
 */
public class SimulatedJobProcessor implements JobProcessor {

    private final MqttClientManager mqtt;

    public SimulatedJobProcessor(MqttClientManager mqtt) {
        this.mqtt = mqtt;
    }

    @Override
    public JobResult process(Job job) throws Exception {
        long started = System.currentTimeMillis();

        // ---- Simulate doing work (you can base this on job.estimatedCost if you want) ----
        Thread.sleep(150);

        // ---- Include the reserved DB fileId if this job was a CREATE ----
        Long fileId = FileJobRegistry.get(job.jobId);

        String msgText = job.type + " finished (" + (System.currentTimeMillis() - started) + "ms simulated)";

        // Build the same response shape used elsewhere (with fileId)
        MqttFileResponse done = new MqttFileResponse(
                job.correlationId,
                job.jobId,
                "COMPLETED",
                msgText,
                fileId
        );

        String json = JsonUtil.toJson(done);

        // IMPORTANT: your MqttClientManager exposes publish(String, String),
        // not getClient().publish(...). Use the helper directly.
        mqtt.publish(job.replyTopic, json);

        // Clean up the mapping to avoid memory growth
        if (fileId != null) {
            FileJobRegistry.remove(job.jobId);
        }

        // Return a simple success result.
        // If your JobResult constructor differs, tell me or paste JobResult.java and I’ll align it.
        return new JobResult(true, msgText);
    }
}