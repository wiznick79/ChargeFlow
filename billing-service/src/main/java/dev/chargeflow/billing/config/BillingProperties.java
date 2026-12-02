package dev.chargeflow.billing.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("chargeflow.billing")
public record BillingProperties(
        @DefaultValue("5s") Duration kafkaSendTimeout,
        @DefaultValue Outbox outbox,
        @DefaultValue Retry retry,
        @DefaultValue Retention retention) {

    /**
     * @param outbox    how long published {@code outbox} rows are kept; zero disables the retention job
     * @param batchSize rows deleted per statement
     * @param interval  delay between retention runs
     * @param maxBatchesPerRun most batches one run deletes; the rest is left for the next run
     */
    public record Retention(
            @DefaultValue("7d") Duration outbox,
            @DefaultValue("5000") int batchSize,
            @DefaultValue("1h") Duration interval,
            @DefaultValue("100") int maxBatchesPerRun) {
        public Retention {
            if (outbox.isNegative() || batchSize <= 0 || interval.isZero() || interval.isNegative()
                    || maxBatchesPerRun <= 0) {
                throw new IllegalArgumentException(
                        "retention.outbox must be >= 0, batch-size > 0, interval > 0 and max-batches-per-run > 0");
            }
        }
    }

    public record Outbox(
            @DefaultValue("500ms") Duration pollInterval,
            @DefaultValue("50") int batchSize) {
    }

    /** @param maxElapsed how long a failure that is not transient is retried before it is dead-lettered */
    public record Retry(@DefaultValue("32s") Duration maxElapsed) {
    }
}
