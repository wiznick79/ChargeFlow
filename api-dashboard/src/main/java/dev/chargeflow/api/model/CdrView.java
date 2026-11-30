package dev.chargeflow.api.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "A priced charge detail record. energyAmount + startFee + idleFee = amount.")
public record CdrView(
        UUID id,
        UUID sessionId,
        String stationId,
        String idTag,
        Instant startedAt,
        Instant stoppedAt,
        long energyWh,
        int idleMinutes,
        BigDecimal energyAmount,
        BigDecimal startFee,
        BigDecimal idleFee,
        BigDecimal amount,
        String currency,
        int tariffVersion,
        Instant createdAt) {
}
