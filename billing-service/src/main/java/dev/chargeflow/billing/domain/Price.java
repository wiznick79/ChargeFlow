package dev.chargeflow.billing.domain;

import java.math.BigDecimal;

/** The priced breakdown of one session. Every amount has scale {@link Pricer#SCALE}; total is their exact sum. */
public record Price(
        BigDecimal energyAmount,
        BigDecimal startFee,
        BigDecimal idleFee,
        int idleMinutes,
        BigDecimal total) {
}
