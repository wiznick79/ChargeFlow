package dev.chargeflow.common.event;

import java.time.Instant;
import java.util.UUID;

public record StationBooted(
        UUID eventId,
        String stationId,
        Instant occurredAt,
        Instant receivedAt,
        int version,
        String vendor,
        String model,
        String firmwareVersion) implements StationEvent {
}
