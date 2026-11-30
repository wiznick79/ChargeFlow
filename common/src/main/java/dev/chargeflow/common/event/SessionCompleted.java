package dev.chargeflow.common.event;

import java.time.Instant;
import java.util.UUID;

/**
 * Published on {@code session.completed} (key: sessionId) when a transaction has been stopped
 * and the session finalized.
 */
public record SessionCompleted(
        UUID eventId,
        UUID sessionId,
        String stationId,
        int connectorId,
        String idTag,
        Instant startedAt,
        Instant stoppedAt,
        long energyWh,
        int version) {

    public static final int CURRENT_VERSION = 1;
}
