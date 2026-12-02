package dev.chargeflow.session.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("chargeflow.session")
public record SessionProperties(
        @DefaultValue("3m") Duration onlineTtl,
        @DefaultValue("5s") Duration kafkaSendTimeout,
        @DefaultValue("60s") Duration counterSeedInterval,
        @DefaultValue("100000") long counterSeedHeadroom,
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

    public SessionProperties {
        if (counterSeedInterval.isZero() || counterSeedInterval.isNegative()) {
            throw new IllegalArgumentException("counter-seed-interval must be positive");
        }
        if (counterSeedHeadroom < 0) {
            throw new IllegalArgumentException("counter-seed-headroom must be >= 0");
        }
    }
}
