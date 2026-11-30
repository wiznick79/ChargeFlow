package dev.chargeflow.billing.messaging;

public interface OutboxPublisher {

    /** Sends the message and returns only after the broker acknowledged it; throws otherwise. */
    void publish(String topic, String key, String payload);
}
