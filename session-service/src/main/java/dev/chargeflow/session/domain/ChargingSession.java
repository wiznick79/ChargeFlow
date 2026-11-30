package dev.chargeflow.session.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One OCPP transaction. Identified by the natural key (stationId, transactionId); {@code id} is the
 * surrogate used downstream (billing, API).
 *
 * <p>{@code lastEnergyAt} is the time of the latest reading that increased the energy; it is null
 * until the first such reading. While {@link Status#INCOMPLETE} (stop seen before start), the
 * start-related fields are null.
 */
public record ChargingSession(
        UUID id,
        String stationId,
        long transactionId,
        Integer connectorId,
        String idTag,
        Status status,
        Instant startedAt,
        Instant stoppedAt,
        Long meterStartWh,
        Long meterStopWh,
        Long energyWh,
        Instant lastEnergyAt) {

    public enum Status {
        ACTIVE,
        COMPLETED,
        INCOMPLETE
    }
}
