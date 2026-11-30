package dev.chargeflow.billing.domain;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * An immutable, versioned price list. {@code startFee} is charged once per billable session,
 * {@code idleFeePerMin} for each full minute the car stays plugged in after charging ended.
 */
public record Tariff(
        int version,
        BigDecimal pricePerKwh,
        BigDecimal startFee,
        BigDecimal idleFeePerMin,
        String currency,
        Instant validFrom) {
}
