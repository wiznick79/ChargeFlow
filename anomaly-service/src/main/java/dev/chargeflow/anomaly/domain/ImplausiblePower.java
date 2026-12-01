package dev.chargeflow.anomaly.domain;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Average power over the charging window ({@code startedAt} to {@code chargingEndedAt}, the stop time
 * when that is unknown) above the limit: the meter or the clock is wrong, or the energy is not real.
 * A window shorter than {@code minChargingSeconds} is ignored (a division by almost nothing). The
 * comparison is exact: exactly at the limit is not a finding.
 */
public class ImplausiblePower implements AnomalyRule {

    public static final String NAME = "IMPLAUSIBLE_POWER";

    private final double maxPowerKw;
    private final long minChargingSeconds;

    public ImplausiblePower(double maxPowerKw, long minChargingSeconds) {
        this.maxPowerKw = maxPowerKw;
        this.minChargingSeconds = minChargingSeconds;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<Finding> evaluate(SessionFact fact, SessionHistory history) {
        Duration window = Duration.between(fact.startedAt(), fact.chargingEnd());
        // a negative window (charging ended before the start: bad clock) says nothing about power
        if (window.isNegative() || window.isZero() || window.compareTo(Duration.ofSeconds(minChargingSeconds)) < 0) {
            return List.of();
        }
        long millis = window.toMillis();
        // energyWh / (millis / 3 600 000 h) / 1000 = kW; compared as
        // energyWh * 3 600 000 > limitKw * 1000 * millis, without rounding
        BigDecimal energyTimesHour = BigDecimal.valueOf(fact.energyWh()).multiply(BigDecimal.valueOf(3_600_000L));
        BigDecimal limit = BigDecimal.valueOf(maxPowerKw).multiply(BigDecimal.valueOf(1000L))
                .multiply(BigDecimal.valueOf(millis));
        if (energyTimesHour.compareTo(limit) <= 0) {
            return List.of();
        }
        double averageKw = energyTimesHour.divide(BigDecimal.valueOf(millis).multiply(BigDecimal.valueOf(1000L)),
                MathContext.DECIMAL64).doubleValue();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("stationId", fact.stationId());
        detail.put("energyWh", fact.energyWh());
        detail.put("windowSeconds", window.toSeconds());
        detail.put("averagePowerKw", Math.round(averageKw * 100.0) / 100.0);
        detail.put("limitKw", maxPowerKw);
        return List.of(new Finding(NAME, Severity.HIGH, fact.sessionId(), detail));
    }
}
