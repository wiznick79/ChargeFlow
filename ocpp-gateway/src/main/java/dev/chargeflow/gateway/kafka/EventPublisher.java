package dev.chargeflow.gateway.kafka;

import dev.chargeflow.common.event.StationEvent;

public interface EventPublisher {

    /**
     * Publishes the event and returns only once the broker has acknowledged it.
     *
     * @throws EventPublishException if it could not be published
     */
    void publish(StationEvent event);
}
