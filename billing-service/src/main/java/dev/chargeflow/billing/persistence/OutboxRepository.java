package dev.chargeflow.billing.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Optional;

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

    public long countUnpublished() {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single();
    }
}
