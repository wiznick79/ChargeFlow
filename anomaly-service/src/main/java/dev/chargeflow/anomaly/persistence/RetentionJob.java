package dev.chargeflow.anomaly.persistence;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * Retention of the {@code processed_event} ledger, run on a fixed delay by the scheduling config. Each run
 * deletes at most {@code maxBatchesPerRun} batches, so an old backlog drains over several runs. A failed run
 * is logged and counted, never thrown: the next tick retries. A zero age disables it.
 */
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);

    private final ProcessedEventRetention retention;
    private final Duration age;
    private final int batchSize;
    private final int maxBatchesPerRun;
    private final Counter deletedCounter;
    private final Counter failures;

    public RetentionJob(ProcessedEventRetention retention, Duration age, int batchSize, int maxBatchesPerRun,
                        MeterRegistry metrics) {
        this.retention = retention;
        this.age = age;
        this.batchSize = batchSize;
        this.maxBatchesPerRun = maxBatchesPerRun;
        this.deletedCounter = metrics.counter("chargeflow.retention.deleted", "table", "processed_event");
        this.failures = metrics.counter("chargeflow.retention.failures");
    }

    public void run() {
        if (age.isZero()) {
            return;
        }
        try {
            int deleted = retention.deleteOlderThan(age, batchSize, maxBatchesPerRun, deletedCounter::increment);
            if (deleted > 0) {
                log.info("Retention deleted {} processed_event rows older than {}", deleted, age);
            }
        } catch (RuntimeException e) {
            failures.increment();
            log.warn("processed_event retention failed, retrying at the next run: {}", e.toString());
        }
    }
}
