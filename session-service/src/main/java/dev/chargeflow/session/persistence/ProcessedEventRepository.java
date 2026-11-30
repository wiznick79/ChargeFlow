package dev.chargeflow.session.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.UUID;

/** The idempotency ledger: which event ids have been applied. */
public class ProcessedEventRepository {

    private final JdbcClient jdbc;

    public ProcessedEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records the event id. Must run in the same transaction that applies the event, so that the
     * marker and the effects commit (or roll back) together.
     *
     * @return true if this is the first time the id is seen; false if it was already processed
     */
    public boolean markProcessed(UUID eventId) {
        return jdbc.sql("INSERT INTO processed_event (event_id) VALUES (:id) ON CONFLICT DO NOTHING")
                .param("id", eventId)
                .update() == 1;
    }
}
