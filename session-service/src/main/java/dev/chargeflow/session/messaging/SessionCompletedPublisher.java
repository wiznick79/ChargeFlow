package dev.chargeflow.session.messaging;

import dev.chargeflow.common.event.SessionCompleted;

public interface SessionCompletedPublisher {

    /** Publishes and returns only after the broker acknowledged. Throws if it could not. */
    void publish(SessionCompleted event);
}
