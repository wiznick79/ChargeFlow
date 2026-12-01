package dev.chargeflow.api.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Schema(description = "A finding of one anomaly rule about one session (ADR 0013). At most one per session and rule.")
public record AnomalyView(
        UUID id,
        UUID sessionId,
        @Schema(description = "IMPLAUSIBLE_POWER, OVERLAPPING_CARD_USE or IDLE_ZERO_ENERGY") String rule,
        @Schema(description = "HIGH or MEDIUM") String severity,
        @Schema(description = "Rule-specific facts behind the finding") Map<String, Object> detail,
        Instant detectedAt,
        @Schema(description = "Human-readable explanation, when one has been written; null otherwise") String explanation) {
}
