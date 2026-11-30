package dev.chargeflow.api.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

public record SessionView(
        UUID id,
        String stationId,
        long transactionId,
        Integer connectorId,
        String idTag,
        @Schema(description = "ACTIVE, COMPLETED, or INCOMPLETE (a stop was seen but the start was not)")
        String status,
        Instant startedAt,
        Instant stoppedAt,
        Long meterStartWh,
        Long meterStopWh,
        @Schema(description = "Energy delivered so far (ACTIVE) or in total (COMPLETED)") Long energyWh) {
}
