package dev.chargeflow.common.event;

import java.time.Instant;
import java.util.UUID;

/**
 * Published on {@code session.completed} (key: sessionId) when a transaction has been stopped
 * and the session finalized.
 *
 * <p>{@code chargingEndedAt} is when the energy reading last increased. The time from
 * {@code chargingEndedAt} to {@code stoppedAt} is idle time (car still plugged in). When the
 * station sent no meter values it equals {@code stoppedAt}, so there is no idle time to bill.
 * Consumers must tolerate it being null (events written before the field existed).
 */
public record SessionCompleted(
        UUID eventId,
        UUID sessionId,
        String stationId,
        int connectorId,
        String idTag,
        Instant startedAt,
        Instant stoppedAt,
        Instant chargingEndedAt,
        long energyWh,
        int version) {

    public static final int CURRENT_VERSION = 1;
}
