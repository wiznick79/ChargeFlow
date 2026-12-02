package dev.chargeflow.session.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("chargeflow.session")
public record SessionProperties(
        @DefaultValue("3m") Duration onlineTtl,
        @DefaultValue("5s") Duration kafkaSendTimeout,
        @DefaultValue("60s") Duration counterSeedInterval,
        @DefaultValue Retry retry,
        @DefaultValue Retention retention) {

    /** @param maxElapsed how long a failure that is not transient is retried before it is dead-lettered */
    public record Retry(@DefaultValue("32s") Duration maxElapsed) {
    }

    /**
     * @param processedEvent how long {@code processed_event} rows are kept; zero disables the retention job
     * @param batchSize      rows deleted per statement
     */
    public record Retention(@DefaultValue("14d") Duration processedEvent, @DefaultValue("5000") int batchSize) {
        public Retention {
            if (processedEvent.isNegative() || batchSize <= 0) {
                throw new IllegalArgumentException("retention.processed-event must be >= 0 and batch-size > 0");
            }
        }
    }
}
