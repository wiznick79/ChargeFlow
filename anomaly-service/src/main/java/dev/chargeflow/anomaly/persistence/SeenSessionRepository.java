package dev.chargeflow.anomaly.persistence;

import dev.chargeflow.anomaly.domain.SessionFact;
import dev.chargeflow.anomaly.domain.SessionHistory;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * {@code seen_session}: the sessions the service has evaluated, which is the history the overlap rule
 * reads. Nothing deletes from it yet (retention is out of scope, see ADR 0013).
 */
public class SeenSessionRepository implements SessionHistory {

    private final JdbcClient jdbc;
    private final Duration lookback;

    /** @param lookback how long before the asked-for window a session may have started and still be returned */
    public SeenSessionRepository(JdbcClient jdbc, Duration lookback) {
        this.jdbc = jdbc;
        this.lookback = lookback;
    }

    /**
     * Serializes work on one card until the transaction ends, so two overlapping sessions handled by
     * different consumer threads cannot both miss each other: the second one sees the first one's row.
     * Must run inside the transaction.
     */
    public void lockCard(String idTag) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:idTag, 0))").param("idTag", idTag)
                .query().singleRow();
    }

    @Override
    public List<SessionFact> sessionsOfCard(String idTag, Instant from, Instant to) {
        return jdbc.sql("""
                        SELECT session_id, event_id, station_id, id_tag, started_at, stopped_at, charging_ended_at, energy_wh
                        FROM seen_session
                        WHERE id_tag = :idTag AND started_at >= :earliestStart AND started_at <= :to
                          AND stopped_at >= :from""")
                .param("idTag", idTag)
                .param("earliestStart", from.minus(lookback).atOffset(ZoneOffset.UTC))
                .param("from", from.atOffset(ZoneOffset.UTC))
                .param("to", to.atOffset(ZoneOffset.UTC))
                .query(SeenSessionRepository::map).list();
    }

    /** @return true if the session was not known yet */
    public boolean insertIfAbsent(SessionFact fact) {
        return jdbc.sql("""
                        INSERT INTO seen_session (session_id, event_id, station_id, id_tag, started_at, stopped_at,
                                                  charging_ended_at, energy_wh)
                        VALUES (:sessionId, :eventId, :stationId, :idTag, :startedAt, :stoppedAt, :chargingEndedAt, :energyWh)
                        ON CONFLICT (session_id) DO NOTHING""")
                .param("sessionId", fact.sessionId())
                .param("eventId", fact.eventId())
                .param("stationId", fact.stationId())
                .param("idTag", fact.idTag())
                .param("startedAt", fact.startedAt().atOffset(ZoneOffset.UTC))
                .param("stoppedAt", fact.stoppedAt().atOffset(ZoneOffset.UTC))
                .param("chargingEndedAt", fact.chargingEndedAt() == null ? null : fact.chargingEndedAt().atOffset(ZoneOffset.UTC))
                .param("energyWh", fact.energyWh())
                .update() == 1;
    }

    private static SessionFact map(ResultSet rs, int row) throws SQLException {
        return new SessionFact(rs.getObject("event_id", UUID.class), rs.getObject("session_id", UUID.class),
                rs.getString("station_id"), rs.getString("id_tag"), instant(rs, "started_at"),
                instant(rs, "stopped_at"), instant(rs, "charging_ended_at"), rs.getLong("energy_wh"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, java.time.OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
