package dev.chargeflow.common.event;

import java.time.Instant;
import java.util.UUID;

/** {@code transactionId} is allocated by the gateway and unique across the network. */
public record TransactionStarted(
        UUID eventId,
        String stationId,
        Instant occurredAt,
        Instant receivedAt,
        int version,
        long transactionId,
        int connectorId,
        String idTag,
        long meterStartWh) implements StationEvent {
}
