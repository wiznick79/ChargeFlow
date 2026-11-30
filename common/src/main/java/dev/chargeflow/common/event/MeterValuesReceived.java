package dev.chargeflow.common.event;

import java.time.Instant;
import java.util.UUID;

/**
 * {@code energyWh} is the cumulative Energy.Active.Import.Register reading.
 * {@code transactionId} and {@code powerW} are optional (null when absent).
 */
public record MeterValuesReceived(
        UUID eventId,
        String stationId,
        Instant occurredAt,
        Instant receivedAt,
        int version,
        int connectorId,
        Long transactionId,
        long energyWh,
        Integer powerW) implements StationEvent {
}
