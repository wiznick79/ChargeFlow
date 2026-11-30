package dev.chargeflow.api.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;

/** Live state of a station, read from Redis. */
public record StationView(
        String id,
        @Schema(description = "True while the station has sent a message recently (Redis TTL flag)") boolean online,
        @Schema(description = "Station-level status, e.g. AVAILABLE or FAULTED; null until reported") String status,
        Instant lastSeen,
        Instant lastHeartbeat,
        String vendor,
        String model,
        String firmwareVersion,
        Integer latestPowerW,
        Long latestEnergyWh,
        @Schema(description = "Id of the most recently started session that is still running, if any")
        String activeSessionId,
        List<ConnectorView> connectors) {
}
