package dev.chargeflow.anomaly.persistence;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Duration;

/**
 * Hourly (configurable) retention of the {@code processed_event} ledger. A failed run is logged and
 * counted, never thrown: the next tick retries. A zero age disables it.
 */
public class RetentionJob {

    public static final String DEFAULT_INTERVAL = "1h";

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);

    private final ProcessedEventRetention retention;
    private final Duration age;
    private final int batchSize;
    private final MeterRegistry metrics;

    public RetentionJob(ProcessedEventRetention retention, Duration age, int batchSize, MeterRegistry metrics) {
        this.retention = retention;
        this.age = age;
        this.batchSize = batchSize;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${chargeflow.anomaly.retention.interval:" + DEFAULT_INTERVAL + "}")
    public void run() {
        if (age.isZero()) {
            return;
        }
        try {
            int deleted = retention.deleteOlderThan(age, batchSize);
            if (deleted > 0) {
                metrics.counter("chargeflow.retention.deleted", "table", "processed_event").increment(deleted);
                log.info("Retention deleted {} processed_event rows older than {}", deleted, age);
            }
        } catch (RuntimeException e) {
            metrics.counter("chargeflow.retention.failures").increment();
            log.warn("processed_event retention failed, retrying at the next run: {}", e.toString());
        }
    }
}
