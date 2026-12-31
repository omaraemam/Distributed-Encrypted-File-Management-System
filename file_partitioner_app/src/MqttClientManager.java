import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MqttClientManager {
    private final String brokerUrl;
    private final String clientId;
    private MqttClient client;
    private final Map<String, IMqttMessageListener> topicListeners = new ConcurrentHashMap<>();

    public MqttClientManager(String host, int port, String clientId) {
        this.brokerUrl = "tcp://" + host + ":" + port;
        this.clientId = clientId;
    }

    public synchronized void connect() throws Exception {
        client = new MqttClient(brokerUrl, clientId, new MemoryPersistence());
        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setAutomaticReconnect(true);
        opts.setCleanSession(true);
        opts.setKeepAliveInterval(20);
        opts.setConnectionTimeout(10);

        client.setCallback(new MqttCallbackExtended() {
            @Override public void connectComplete(boolean reconnect, String serverURI) {
                System.out.println("[PARTITIONER][MQTT] connectComplete(reconnect=" + reconnect + ")");
                if (reconnect) {
                    topicListeners.forEach((topic, listener) -> {
                        try {
                            client.subscribe(topic, 1, listener);
                            System.out.println("[PARTITIONER][MQTT] Resubscribed: " + topic);
                        } catch (Exception e) { e.printStackTrace(); }
                    });
                }
            }
            @Override public void connectionLost(Throwable cause) {
                System.out.println("[PARTITIONER][MQTT] connectionLost: " + (cause != null ? cause.getMessage() : "unknown"));
            }
            @Override public void messageArrived(String topic, MqttMessage message) { /* unused */ }
            @Override public void deliveryComplete(IMqttDeliveryToken token) { /* no-op */ }
        });

        client.connect(opts);
        System.out.println("[PARTITIONER][MQTT] Connected: " + brokerUrl + " as " + clientId);
    }

    public boolean isConnected() { return client != null && client.isConnected(); }

    public synchronized void subscribe(String topic, IMqttMessageListener listener) throws Exception {
        topicListeners.put(topic, listener);
        if (client != null && client.isConnected()) {
            try { client.unsubscribe(topic); } catch (Exception ignored) {}
            client.subscribe(topic, 1, listener);
        }
    }

    public void publish(String topic, String payload) {
        try {
            MqttMessage msg = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
            msg.setQos(1);
            msg.setRetained(false);
            client.publish(topic, msg);
            System.out.println("[PARTITIONER][MQTT] Published | topic=" + topic + " | payload=" + payload);
        } catch (Exception e) {
            System.err.println("[PARTITIONER][MQTT] Publish error: " + e.getMessage());
        }
    }
}