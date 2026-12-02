package dev.chargeflow.billing.messaging;

import dev.chargeflow.billing.persistence.OutboxRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * Retention of published {@code outbox} rows, run on a fixed delay by {@code OutboxSchedulingConfig}.
 * A failed run is logged and counted, never thrown: the next tick retries. A zero age disables it.
 */
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);

    private final OutboxRepository outbox;
    private final Duration age;
    private final int batchSize;
    private final int maxBatchesPerRun;
    private final MeterRegistry metrics;
    private final Counter failures;

    public RetentionJob(OutboxRepository outbox, Duration age, int batchSize, int maxBatchesPerRun,
                        MeterRegistry metrics) {
        this.outbox = outbox;
        this.age = age;
        this.batchSize = batchSize;
        this.maxBatchesPerRun = maxBatchesPerRun;
        this.metrics = metrics;
        this.failures = metrics.counter("chargeflow.retention.failures");
    }

    public void run() {
        if (age.isZero()) {
            return;
        }
        try {
            Counter deletedCounter = metrics.counter("chargeflow.retention.deleted", "table", "outbox");
            int deleted = outbox.deletePublishedBefore(age, batchSize, maxBatchesPerRun, deletedCounter::increment);
            if (deleted > 0) {
                log.info("Retention deleted {} published outbox rows older than {}", deleted, age);
            }
        } catch (RuntimeException e) {
            failures.increment();
            log.warn("outbox retention failed, retrying at the next run: {}", e.toString());
        }
    }
}
