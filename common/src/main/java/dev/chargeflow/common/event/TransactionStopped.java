package dev.chargeflow.common.event;

import java.time.Instant;
import java.util.UUID;

/** {@code idTag} and {@code reason} are optional (null when absent). */
public record TransactionStopped(
        UUID eventId,
        String stationId,
        Instant occurredAt,
        Instant receivedAt,
        int version,
        long transactionId,
        String idTag,
        long meterStopWh,
        String reason) implements StationEvent {
}
