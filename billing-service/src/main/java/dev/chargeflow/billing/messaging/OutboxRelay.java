package dev.chargeflow.billing.messaging;

import dev.chargeflow.billing.persistence.OutboxRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Relays outbox rows to Kafka, oldest first, one transaction per row: lock the row, publish and
 * wait for the ack, mark it published, commit. If publishing fails the row stays unpublished and
 * the next poll retries it; nothing is lost. If the process dies after the ack but before the
 * commit, the row is sent again: delivery is at-least-once, and consumers deduplicate on the CDR
 * id (which is stable per session).
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final TransactionTemplate tx;
    private final OutboxRepository outbox;
    private final OutboxPublisher publisher;
    private final MeterRegistry metrics;
    private final int batchSize;

    public OutboxRelay(TransactionTemplate tx, OutboxRepository outbox, OutboxPublisher publisher,
                       MeterRegistry metrics, int batchSize) {
        this.tx = tx;
        this.outbox = outbox;
        this.publisher = publisher;
        this.metrics = metrics;
        this.batchSize = batchSize;
        Gauge.builder("chargeflow.billing.outbox.pending", outbox, OutboxRepository::countUnpublished)
                .description("Outbox rows not yet published to Kafka")
                .register(metrics);
    }

    /** Publishes up to one batch; stops at the first failure and returns how many rows were sent. */
    public int publishPending() {
        int sent = 0;
        try {
            while (sent < batchSize && Boolean.TRUE.equals(tx.execute(status -> publishOldest()))) {
                sent++;
            }
        } catch (RuntimeException e) {
            log.warn("Outbox relay failed, will retry on the next poll: {}", e.toString());
            metrics.counter("chargeflow.billing.outbox.failures").increment();
        }
        return sent;
    }

    private boolean publishOldest() {
        var row = outbox.lockOldestUnpublished();
        if (row.isEmpty()) {
            return false;
        }
        publisher.publish(row.get().topic(), row.get().key(), row.get().payload());
        outbox.markPublished(row.get().id());
        metrics.counter("chargeflow.billing.outbox.published", "topic", row.get().topic()).increment();
        return true;
    }
}
