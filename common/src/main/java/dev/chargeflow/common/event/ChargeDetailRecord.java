package dev.chargeflow.common.event;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Published on {@code billing.cdr-created} (key: sessionId) after the CDR is persisted.
 * {@code amount} is money: always BigDecimal, always paired with {@code currency}.
 */
public record ChargeDetailRecord(
        UUID id,
        UUID sessionId,
        String stationId,
        long energyWh,
        BigDecimal amount,
        String currency,
        int tariffVersion,
        Instant createdAt,
        int version) {

    public static final int CURRENT_VERSION = 1;
}
