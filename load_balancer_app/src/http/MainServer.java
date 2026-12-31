import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;

public class MainServer {

    // Prefer using MqttConfig constants to avoid drift with docker-compose env
    private static final String GUI_FILES_REQUEST_TOPIC  = MqttConfig.GUI_FILES_REQUEST;   // CREATE | DELETE
    private static final String GUI_FILES_RESPONSE_TOPIC = MqttConfig.GUI_FILES_RESPONSE;  // unified responses
    private static final String GUI_FILES_EXPORT_TOPIC   = MqttConfig.GUI_FILES_EXPORT;    // EXPORT
    private static final String GUI_FILES_READ_TOPIC     = MqttConfig.GUI_FILES_READ;      // READ
    private static final String GUI_FILES_WRITE_TOPIC    = MqttConfig.GUI_FILES_WRITE;     // WRITE / WRITE_CHUNK

    // Ping test topics (unchanged)
    private static final String GUI_PING_TOPIC      = "gui/ping";
    private static final String GUI_PING_RESP_TOPIC = "gui/ping/response";

    public static void main(String[] args) throws Exception {

        // -------------------------
        // 1) HTTP server
        // -------------------------
        int port = Integer.parseInt(getenvOrDefault("LB_HTTP_PORT", "1234"));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newCachedThreadPool());

        // Mount HTTP endpoints
        AuthServer.registerHandlers(server);
        FilesApi.register(server);
        AdminLogsApi.register(server);
        SharesApi.register(server); // Shares API

        // NEW: register health endpoints (no imports needed; default package)
        HealthApi.register(server);

        // NEW: Performance / usage metrics endpoint
        server.createContext("/api/metrics", AdminMetricsApi.handler());
        System.out.println("[LB] Registered endpoint: GET /api/metrics");

        server.start();
        System.out.println("[LB] HTTP server running on port " + port);

        // -------------------------
        // 2) MQTT bootstrap
        // -------------------------
        String brokerHost = getenvOrDefault("MQTT_BROKER", "mqtt-broker");
        int brokerPort    = Integer.parseInt(getenvOrDefault("MQTT_PORT", "1883"));

        MqttClientManager mqtt = new MqttClientManager(brokerHost, brokerPort, "load-balancer");

        // Health checker handle for shutdown
        final HealthCheckService[] healthHolder = new HealthCheckService[1];

        try {
            System.out.println("[MQTT] Connecting to tcp://" + brokerHost + ":" + brokerPort);
            mqtt.connect();

            // -------------------------
            // 2.5) Start storage health checks (NEW)
            // -------------------------
            HealthCheckService health = HealthCheckService.createFromEnv();
            health.start();
            healthHolder[0] = health;

            // -------------------------
            // 3) Job system
            // -------------------------
            SchedulingMode mode = SchedulingMode.fromEnv(System.getenv("SCHED_MODE"));

            Scheduler scheduler = switch (mode) {
                case SJN      -> new SJNScheduler();
                case PRIORITY -> new PriorityScheduler();
                default       -> new FCFSScheduler();
            };

            int workers = Integer.parseInt(System.getenv().getOrDefault("LB_WORKERS", "8"));

            JobProcessor processor = new MqttPartitionerJobProcessor(mqtt);
            JobSystem jobSystem = new JobSystem(scheduler, processor, workers);

            boolean demo = "true".equalsIgnoreCase(System.getenv().getOrDefault("SCHED_DEMO", "false"));
            if (demo) {
                SchedulerDemo.run(jobSystem);
            }

            // -------------------------
            // 4) Log routing config (informational)
            // -------------------------
            String schedMode = getenvOrDefault("SCHED_MODE", "hash");
            String chunkNodesCsv = getenvOrDefault("CHUNK_NODES", "");
            List<String> chunkNodes = Arrays.stream(chunkNodesCsv.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).toList();

            System.out.println("[LB] Routing config: SCHED_MODE=" + schedMode
                    + " | CHUNK_NODES=" + (chunkNodes.isEmpty() ? "(none)" : chunkNodes)
                    + " | LB_WORKERS=" + workers);

            if (PartitionRouter.chunkRoutingEnabled()) {
                System.out.println("[LB] Chunk routing ENABLED (per-node topics will be used by handlers that support it).");
            } else {
                System.out.println("[LB] Chunk routing DISABLED (global FP topic in use).");
            }

            // -------------------------
            // 5) Subscribe GUI topics
            // -------------------------
            GuiFileMqttHandler handler = new GuiFileMqttHandler(mqtt, jobSystem, GUI_FILES_RESPONSE_TOPIC);

            mqtt.subscribe(GUI_FILES_REQUEST_TOPIC, handler); System.out.println("[MQTT] Subscribed: " + GUI_FILES_REQUEST_TOPIC);
            mqtt.subscribe(GUI_FILES_EXPORT_TOPIC,  handler); System.out.println("[MQTT] Subscribed: " + GUI_FILES_EXPORT_TOPIC);
            mqtt.subscribe(GUI_FILES_READ_TOPIC,    handler); System.out.println("[MQTT] Subscribed: " + GUI_FILES_READ_TOPIC);
            mqtt.subscribe(GUI_FILES_WRITE_TOPIC,   handler); System.out.println("[MQTT] Subscribed: " + GUI_FILES_WRITE_TOPIC);

            mqtt.subscribe(GUI_PING_TOPIC, (topic, message) -> {
                long now = System.currentTimeMillis();
                String payload = new String(message.getPayload());
                System.out.println("[MQTT] Ping received from GUI | payload=" + payload);
                mqtt.publish(GUI_PING_RESP_TOPIC, "pong from LB @ " + now);
            });
            System.out.println("[MQTT] Subscribed: " + GUI_PING_TOPIC);

            mqtt.subscribe("reply/test", (topic, message) -> { /* no-op */ });
            System.out.println("[MQTT] Subscribed: reply/test");

            mqtt.publish("lb/test", "hello from LB");

            // -------------------------
            // 6) Keep main alive
            // -------------------------
            System.out.println("[LB] Ready. Holding main thread...");
            new java.util.concurrent.CountDownLatch(1).await();

        } catch (Exception e) {
            System.err.println("[LB] MQTT init failed: " + e.getMessage());
            e.printStackTrace();
        } finally {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try { server.stop(0); }       catch (Exception ignored) {}
                try {
                    if (healthHolder[0] != null) healthHolder[0].stop(); // stop health checker
                } catch (Exception ignored) {}
                try { mqtt.disconnect(); }    catch (Exception ignored) {}
                System.out.println("[LB] Shutdown complete.");
            }));
        }
    }

    private static String getenvOrDefault(String key, String def) {
        String v = System.getenv(key);
        return (v == null || v.isEmpty()) ? def : v;
    }
}