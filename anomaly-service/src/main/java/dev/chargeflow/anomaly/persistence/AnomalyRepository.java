package dev.chargeflow.anomaly.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.explain.ExplanationStore;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

/** {@code anomaly} and the {@code processed_event} ledger. */
public class AnomalyRepository implements ExplanationStore {

    private final JdbcClient jdbc;

    public AnomalyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records the event id; run it in the transaction that applies the event.
     *
     * @return true the first time the id is seen
     */
    public boolean markProcessed(UUID eventId) {
        return jdbc.sql("INSERT INTO processed_event (event_id) VALUES (:id) ON CONFLICT DO NOTHING")
                .param("id", eventId).update() == 1;
    }

    /** @return true if the finding is new; false if the session already has a finding of this rule */
    public boolean insertIfAbsent(Finding finding, Instant detectedAt) {
        String detail;
        try {
            detail = ChargeFlowJson.mapper().writeValueAsString(finding.detail());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize the detail of " + finding.rule(), e);
        }
        return jdbc.sql("""
                        INSERT INTO anomaly (id, session_id, rule, severity, detail, detected_at)
                        VALUES (:id, :sessionId, :rule, :severity, CAST(:detail AS jsonb), :detectedAt)
                        ON CONFLICT (session_id, rule) DO NOTHING""")
                .param("id", id(finding))
                .param("sessionId", finding.sessionId())
                .param("rule", finding.rule())
                .param("severity", finding.severity().name())
                .param("detail", detail)
                .param("detectedAt", detectedAt.atOffset(ZoneOffset.UTC))
                .update() == 1;
    }

    /** Fills {@code explanation} once; an existing one is never overwritten. */
    @Override
    public void store(Finding finding, String explanation) {
        jdbc.sql("UPDATE anomaly SET explanation = :explanation WHERE id = :id AND explanation IS NULL")
                .param("explanation", explanation)
                .param("id", id(finding))
                .update();
    }

    /** Deterministic, so a replay maps to the same id. */
    static UUID id(Finding finding) {
        return UUID.nameUUIDFromBytes(("anomaly:" + finding.sessionId() + ":" + finding.rule())
                .getBytes(StandardCharsets.UTF_8));
    }
}
