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
 * @param overlapLookback        OverlappingCardUse: only sessions that started at most this long before the
 *                               arriving session started are compared (bounds the history query)
 */
@ConfigurationProperties("chargeflow.anomaly")
public record AnomalyProperties(
        @DefaultValue("350") double maxPowerKw,
        @DefaultValue("30") long idleZeroEnergyMinutes,
        @DefaultValue("10") long minChargingSeconds,
        @DefaultValue("48h") Duration overlapLookback,
        @DefaultValue Retry retry,
        @DefaultValue Retention retention) {

    /** @param maxElapsed how long a failure that is not transient is retried before it is dead-lettered */
    public record Retry(@DefaultValue("32s") Duration maxElapsed) {
    }

    /**
     * @param processedEvent how long {@code processed_event} rows are kept; zero disables the retention job
     * @param batchSize      rows deleted per statement
     * @param interval       delay between retention runs
     * @param maxBatchesPerRun most batches one run deletes; the rest is left for the next run
     */
    public record Retention(
            @DefaultValue("14d") Duration processedEvent,
            @DefaultValue("5000") int batchSize,
            @DefaultValue("1h") Duration interval,
            @DefaultValue("100") int maxBatchesPerRun) {
        public Retention {
            if (processedEvent.isNegative() || batchSize <= 0 || interval.isZero() || interval.isNegative()
                    || maxBatchesPerRun <= 0) {
                throw new IllegalArgumentException("retention.processed-event must be >= 0, batch-size > 0, "
                        + "interval > 0 and max-batches-per-run > 0");
            }
        }
    }

    public AnomalyProperties {
        if (maxPowerKw <= 0 || idleZeroEnergyMinutes < 0 || minChargingSeconds < 0) {
            throw new IllegalArgumentException(
                    "max-power-kw must be > 0, idle-zero-energy-minutes and min-charging-seconds >= 0");
        }
        if (overlapLookback.isZero() || overlapLookback.isNegative()) {
            throw new IllegalArgumentException("overlap-lookback must be positive");
        }
    }
}
