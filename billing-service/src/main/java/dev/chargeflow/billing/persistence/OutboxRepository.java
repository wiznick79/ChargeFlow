package dev.chargeflow.billing.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.util.Optional;
import java.util.function.IntConsumer;

public class OutboxRepository {

    public record OutboxRow(long id, String topic, String key, String payload) {
    }

    private final JdbcClient jdbc;

    public OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Must run in the same transaction as the business change it announces. */
    public void insert(String topic, String key, String payload) {
        jdbc.sql("INSERT INTO outbox (topic, msg_key, payload) VALUES (:topic, :key, :payload)")
                .param("topic", topic)
                .param("key", key)
                .param("payload", payload)
                .update();
    }

    /**
     * Locks the oldest unpublished row for the rest of the transaction. {@code SKIP LOCKED} lets
     * several billing instances relay concurrently without picking the same row.
     */
    public Optional<OutboxRow> lockOldestUnpublished() {
        return jdbc.sql("""
                        SELECT id, topic, msg_key, payload FROM outbox
                        WHERE published_at IS NULL
                        ORDER BY id
                        LIMIT 1
                        FOR UPDATE SKIP LOCKED""")
                .query((rs, row) -> new OutboxRow(rs.getLong("id"), rs.getString("topic"),
                        rs.getString("msg_key"), rs.getString("payload")))
                .optional();
    }

    public void markPublished(long id) {
        jdbc.sql("UPDATE outbox SET published_at = now() WHERE id = :id").param("id", id).update();
    }

    /**
     * Deletes published rows whose {@code published_at} is older than {@code age}, a bounded batch at a
     * time so no statement holds locks for long. Unpublished rows are never touched. Rows locked by a
     * concurrent run (another replica) are skipped. At most {@code maxBatches} batches are deleted per
     * call so a huge backlog cannot keep one run busy for long; the remainder goes in the next run.
     *
     * @param age       zero (or negative) deletes nothing
     * @param batchSize the most rows one DELETE removes; the loop stops after a batch that removed fewer
     * @param maxBatches the most batches this call runs
     * @param onBatch   called with the size of each batch right after it is deleted, so rows deleted
     *                  before a later batch fails are still reported
     * @return the number of rows deleted
     */
    public int deletePublishedBefore(Duration age, int batchSize, int maxBatches, IntConsumer onBatch) {
        if (age.isZero() || age.isNegative()) {
            return 0;
        }
        if (batchSize <= 0 || maxBatches <= 0) {
            throw new IllegalArgumentException("batchSize and maxBatches must be positive");
        }
        double seconds = age.toMillis() / 1000.0;
        int total = 0;
        int batch;
        int batches = 0;
        do {
            batch = jdbc.sql("DELETE FROM outbox WHERE ctid IN ("
                            + "SELECT ctid FROM outbox"
                            + " WHERE published_at IS NOT NULL"
                            + " AND published_at < now() - make_interval(secs => :secs)"
                            + " LIMIT :batch FOR UPDATE SKIP LOCKED)")
                    .param("secs", seconds)
                    .param("batch", batchSize)
                    .update();
            total += batch;
            batches++;
            if (batch > 0) {
                onBatch.accept(batch);
            }
        } while (batch >= batchSize && batches < maxBatches);
        return total;
    }

    public long countUnpublished() {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single();
    }
}
