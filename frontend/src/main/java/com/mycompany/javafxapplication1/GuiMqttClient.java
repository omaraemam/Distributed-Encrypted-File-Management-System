package com.mycompany.javafxapplication1;

import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class GuiMqttClient {

    private String brokerUrl;
    private String clientId;
    private MqttClient client;

    // Track topic -> listener so we can re-subscribe on reconnect
    private final Map<String, IMqttMessageListener> topicListeners = new ConcurrentHashMap<>();

    public GuiMqttClient(String host, int port) {
        this.brokerUrl = "tcp://" + host + ":" + port;
        this.clientId = "gui-" + UUID.randomUUID();
    }

    public synchronized void connect() throws Exception {
        client = new MqttClient(brokerUrl, clientId, new MemoryPersistence());

        MqttConnectOptions options = new MqttConnectOptions();
        options.setCleanSession(true);        // fine: we manually re-subscribe on connectComplete
        options.setAutomaticReconnect(true);
        options.setKeepAliveInterval(20);
        options.setConnectionTimeout(10);

        client.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                System.out.println("[GUI MQTT] connectComplete(reconnect=" + reconnect + ") " + serverURI);
                // Re-subscribe everything we know about (QoS 1)
                topicListeners.forEach((topic, listener) -> {
                    try {
                        client.subscribe(topic, 1, listener);
                        System.out.println("[GUI MQTT] Resubscribed: " + topic);
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }

            @Override
            public void connectionLost(Throwable cause) {
                System.out.println("[GUI MQTT] connectionLost: " + (cause != null ? cause.getMessage() : "unknown"));
            }

            @Override public void messageArrived(String topic, MqttMessage msg) { /* not used globally */ }

            @Override public void deliveryComplete(IMqttDeliveryToken token) { /* no-op */ }
        });

        client.connect(options);
        System.out.println("[GUI MQTT] Connected: " + brokerUrl + " as " + clientId);
    }

    public void disconnectQuietly() {
        try {
            if (client != null && client.isConnected()) {
                client.disconnect();
            }
            if (client != null) {
                client.close();
            }
        } catch (Exception ignored) {}
    }

    public boolean isConnected() {
        return client != null && client.isConnected();
    }

    /**
     * Subscribe with QoS=1 and remember the listener so it is automatically re-applied after reconnect.
     * If a previous listener existed for this topic, we replace it (avoid duplicate callbacks).
     */
    public synchronized void subscribe(String topic, IMqttMessageListener listener) throws Exception {
        topicListeners.put(topic, listener);

        if (client != null && client.isConnected()) {
            try { client.unsubscribe(topic); } catch (Exception ignored) {}
            client.subscribe(topic, 1, listener);
            System.out.println("[GUI MQTT] Subscribed: " + topic);
        } else {
            System.out.println("[GUI MQTT] Saved subscription for later connect: " + topic);
        }
    }

    /** Publish JSON with QoS=1 (reliable), not retained. */
    public void publishJson(String topic, String json) throws Exception {
        MqttMessage msg = new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
        msg.setQos(1);
        msg.setRetained(false);
        client.publish(topic, msg);
        System.out.println("[GUI MQTT] Published | topic=" + topic + " | payload=" + json);
    }
}
