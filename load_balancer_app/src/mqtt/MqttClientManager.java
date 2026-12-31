import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MqttClientManager {

    private final String brokerUrl;
    private final String clientId;
    private MqttClient client;

    // Track topics -> listeners so we can re-subscribe on reconnect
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
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                System.out.println("[MQTT] connectComplete(reconnect=" + reconnect + ")");
                // Only re-subscribe if this was a reconnect (avoid double subscribe on initial connect)
                if (reconnect) {
                    topicListeners.forEach((topic, listener) -> {
                        try {
                            client.subscribe(topic, 1, listener);
                            System.out.println("[MQTT] Resubscribed (reconnect): " + topic);
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    });
                }
            }

            @Override public void connectionLost(Throwable cause) {
                System.out.println("[MQTT] connectionLost: " + (cause != null ? cause.getMessage() : "unknown"));
            }
            @Override public void messageArrived(String topic, MqttMessage message) { /* not used globally */ }
            @Override public void deliveryComplete(org.eclipse.paho.client.mqttv3.IMqttDeliveryToken token) { /* no-op */ }
        });

        client.connect(opts);
        System.out.println("[MQTT] Connected: " + brokerUrl + " as " + clientId);
    }

    public boolean isConnected() {
        return client != null && client.isConnected();
    }

    /**
     * Subscribe with QoS=1 and remember the listener so it is automatically
     * re-applied after reconnect (only when reconnect=true).
     * If a previous listener existed for this topic, we replace it to ensure a single active callback.
     */
    public synchronized void subscribe(String topic, IMqttMessageListener listener) throws Exception {
        topicListeners.put(topic, listener);
        if (client != null && client.isConnected()) {
            try { client.unsubscribe(topic); } catch (Exception ignored) {}
            client.subscribe(topic, 1, listener);
        }
    }

    /** Publish text payload with QoS=1, not retained. */
    public void publish(String topic, String payload) {
        try {
            MqttMessage msg = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
            msg.setQos(1);
            msg.setRetained(false);
            client.publish(topic, msg);
            System.out.println("[MQTT] Published | topic=" + topic + " | payload=" + payload);
        } catch (Exception e) {
            System.err.println("[MQTT] Publish error: " + e.getMessage());
        }
    }

    public synchronized void disconnect() {
        try {
            if (client != null && client.isConnected()) {
                client.disconnect();
            }
            if (client != null) {
                client.close();
            }
        } catch (Exception ignored) {}
    }
}