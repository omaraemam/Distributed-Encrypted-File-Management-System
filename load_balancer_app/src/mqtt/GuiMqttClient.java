import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class GuiMqttClient {

    private final String brokerUrl;
    private final String clientId;
    private MqttClient client;

    // Track topics + listeners so they can be re-subscribed after reconnect
    private final Map<String, IMqttMessageListener> topicListeners = new ConcurrentHashMap<>();

    public GuiMqttClient(String host, int port) {
        this.brokerUrl = "tcp://" + host + ":" + port;
        this.clientId = "gui-" + UUID.randomUUID();
    }

    public synchronized void connect() throws MqttException {
        client = new MqttClient(brokerUrl, clientId, new MemoryPersistence());

        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setAutomaticReconnect(true);
        opts.setCleanSession(true);          // OK because we re-subscribe manually
        opts.setKeepAliveInterval(20);
        opts.setConnectionTimeout(10);

        client.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                System.out.println("[GUI-MQTT] connectComplete (reconnect=" + reconnect + ")");
                // Re-subscribe ALL topics
                topicListeners.forEach((topic, listener) -> {
                    try {
                        client.subscribe(topic, 1, listener);
                        System.out.println("[GUI-MQTT] Resubscribed: " + topic);
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }

            @Override
            public void connectionLost(Throwable cause) {
                System.out.println("[GUI-MQTT] connectionLost: " +
                        (cause != null ? cause.getMessage() : "unknown"));
            }

            @Override public void messageArrived(String topic, MqttMessage msg) { }
            @Override public void deliveryComplete(IMqttDeliveryToken token) { }
        });

        client.connect(opts);
        System.out.println("[GUI-MQTT] Connected: " + brokerUrl + " as " + clientId);
    }

    public boolean isConnected() {
        return client != null && client.isConnected();
    }

    /**
     * Subscribe with QoS 1 and store listener so it can be auto-reapplied on reconnect.
     */
    public synchronized void subscribe(String topic, IMqttMessageListener listener) throws MqttException {
        topicListeners.put(topic, listener);

        if (client != null && client.isConnected()) {
            // Replace previous: ensure only 1 listener per topic
            try { client.unsubscribe(topic); } catch (Exception ignored) {}
            client.subscribe(topic, 1, listener);
            System.out.println("[GUI-MQTT] Subscribed: " + topic);
        }
    }

    public void publishJson(String topic, String json) throws MqttException {
        publishJson(topic, json, 1, false);
    }

    public void publishJson(String topic, String json, int qos, boolean retained) throws MqttException {
        MqttMessage msg = new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
        msg.setQos(qos);
        msg.setRetained(retained);
        client.publish(topic, msg);
        System.out.println("[GUI-MQTT] Published | topic=" + topic + " | payload=" + json);
    }
}