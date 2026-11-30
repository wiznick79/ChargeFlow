package dev.chargeflow.billing.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Pure pricing rules. No {@code double} anywhere: money is BigDecimal.
 *
 * <ul>
 *   <li><b>Energy:</b> {@code energyWh / 1000 × pricePerKwh}, computed exactly, then rounded once.</li>
 *   <li><b>Start fee:</b> flat, once per session.</li>
 *   <li><b>Idle fee:</b> {@code idleFeePerMin × full idle minutes} (partial minutes are not charged).</li>
 *   <li><b>Rounding:</b> each component is rounded to {@link #SCALE} decimals with
 *       {@link #ROUNDING} (commercial rounding); the total is the sum of the rounded components, so
 *       the lines on a CDR always add up exactly.</li>
 *   <li><b>No energy, no charge:</b> a session that delivered 0 Wh costs 0.00 (no start or idle fee).</li>
 * </ul>
 */
public final class Pricer {

    public static final int SCALE = 2;
    public static final RoundingMode ROUNDING = RoundingMode.HALF_UP;

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(SCALE);

    public static Price price(Tariff tariff, long energyWh, long idleSeconds) {
        if (energyWh < 0 || idleSeconds < 0) {
            throw new IllegalArgumentException("energyWh and idleSeconds must not be negative");
        }
        if (energyWh == 0) {
            return new Price(ZERO, ZERO, ZERO, 0, ZERO);
        }
        BigDecimal energyAmount = round(BigDecimal.valueOf(energyWh).movePointLeft(3).multiply(tariff.pricePerKwh()));
        BigDecimal startFee = round(tariff.startFee());
        int idleMinutes = Math.toIntExact(idleSeconds / 60);
        BigDecimal idleFee = round(tariff.idleFeePerMin().multiply(BigDecimal.valueOf(idleMinutes)));
        return new Price(energyAmount, startFee, idleFee, idleMinutes, energyAmount.add(startFee).add(idleFee));
    }

    private static BigDecimal round(BigDecimal value) {
        return value.setScale(SCALE, ROUNDING);
    }

    private Pricer() {
    }
}
