package dev.chargeflow.common.event;

import java.time.Instant;
import java.util.UUID;

public record StationHeartbeat(
        UUID eventId,
        String stationId,
        Instant occurredAt,
        Instant receivedAt,
        int version) implements StationEvent {
}
