package dev.chargeflow.api.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.List;

public record StatsSummary(
        @Schema(description = "Energy delivered by completed sessions, in Wh") long totalEnergyWh,
        SessionCounts sessions,
        long cdrCount,
        @Schema(description = "Revenue per currency (amounts are never mixed across currencies)")
        List<Revenue> revenue,
        long stationsOnline,
        long stationsKnown) {

    public record SessionCounts(long total, long active, long completed, long incomplete) {
    }

    public record Revenue(String currency, BigDecimal amount) {
    }
}
