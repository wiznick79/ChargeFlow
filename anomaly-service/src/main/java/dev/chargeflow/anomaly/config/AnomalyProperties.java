package dev.chargeflow.anomaly.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Rule thresholds and consumer settings ({@code chargeflow.anomaly.*}, ADR 0013).
 *
 * @param maxPowerKw             ImplausiblePower: average power above this is a finding
 * @param idleZeroEnergyMinutes  IdleZeroEnergy: a session without energy longer than this is a finding
 * @param minChargingSeconds     ImplausiblePower: a shorter charging window is not evaluated
 */
@ConfigurationProperties("chargeflow.anomaly")
public record AnomalyProperties(
        @DefaultValue("350") double maxPowerKw,
        @DefaultValue("30") long idleZeroEnergyMinutes,
        @DefaultValue("10") long minChargingSeconds,
        @DefaultValue Retry retry) {

    /** @param maxElapsed how long a failure that is not transient is retried before it is dead-lettered */
    public record Retry(@DefaultValue("32s") Duration maxElapsed) {
    }

    public AnomalyProperties {
        if (maxPowerKw <= 0 || idleZeroEnergyMinutes < 0 || minChargingSeconds < 0) {
            throw new IllegalArgumentException(
                    "max-power-kw must be > 0, idle-zero-energy-minutes and min-charging-seconds >= 0");
        }
    }
}
