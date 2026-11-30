package dev.chargeflow.common.event;

import java.time.Instant;
import java.util.UUID;

/** {@code connectorId} 0 refers to the station as a whole (OCPP convention). */
public record StationStatusChanged(
        UUID eventId,
        String stationId,
        Instant occurredAt,
        Instant receivedAt,
        int version,
        int connectorId,
        ConnectorStatus status,
        String errorCode) implements StationEvent {
}
