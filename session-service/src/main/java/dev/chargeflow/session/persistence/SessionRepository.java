package dev.chargeflow.session.persistence;

import dev.chargeflow.session.domain.ChargingSession;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

public class SessionRepository {

    private static final String COLUMNS = """
            id, station_id, transaction_id, connector_id, id_tag, status,
            started_at, stopped_at, meter_start_wh, meter_stop_wh, energy_wh, last_energy_at""";

    private final JdbcClient jdbc;

    public SessionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Locks the row (if any) until the surrounding transaction ends. */
    public Optional<ChargingSession> findForUpdate(String stationId, long transactionId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM charging_session"
                        + " WHERE station_id = :stationId AND transaction_id = :transactionId FOR UPDATE")
                .param("stationId", stationId)
                .param("transactionId", transactionId)
                .query(SessionRepository::map)
                .optional();
    }

    public Optional<ChargingSession> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM charging_session WHERE id = :id")
                .param("id", id)
                .query(SessionRepository::map)
                .optional();
    }

    /** The highest transaction id stored, 0 for an empty table. */
    public long maxTransactionId() {
        return jdbc.sql("SELECT COALESCE(MAX(transaction_id), 0) FROM charging_session")
                .query(Long.class)
                .single();
    }

    public void insert(ChargingSession s) {
        jdbc.sql("""
                        INSERT INTO charging_session (%s)
                        VALUES (:id, :stationId, :transactionId, :connectorId, :idTag, :status,
                                :startedAt, :stoppedAt, :meterStartWh, :meterStopWh, :energyWh, :lastEnergyAt)"""
                        .formatted(COLUMNS))
                .paramSource(params(s))
                .update();
    }

    public void update(ChargingSession s) {
        jdbc.sql("""
                        UPDATE charging_session SET
                            connector_id = :connectorId, id_tag = :idTag, status = :status,
                            started_at = :startedAt, stopped_at = :stoppedAt,
                            meter_start_wh = :meterStartWh, meter_stop_wh = :meterStopWh,
                            energy_wh = :energyWh, last_energy_at = :lastEnergyAt, updated_at = now()
                        WHERE id = :id""")
                .paramSource(params(s))
                .update();
    }

    private static org.springframework.jdbc.core.namedparam.SqlParameterSource params(ChargingSession s) {
        return new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                .addValue("id", s.id())
                .addValue("stationId", s.stationId())
                .addValue("transactionId", s.transactionId())
                .addValue("connectorId", s.connectorId(), java.sql.Types.INTEGER)
                .addValue("idTag", s.idTag(), java.sql.Types.VARCHAR)
                .addValue("status", s.status().name())
                .addValue("startedAt", toDb(s.startedAt()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("stoppedAt", toDb(s.stoppedAt()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("meterStartWh", s.meterStartWh(), java.sql.Types.BIGINT)
                .addValue("meterStopWh", s.meterStopWh(), java.sql.Types.BIGINT)
                .addValue("energyWh", s.energyWh(), java.sql.Types.BIGINT)
                .addValue("lastEnergyAt", toDb(s.lastEnergyAt()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE);
    }

    private static OffsetDateTime toDb(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant fromDb(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static ChargingSession map(ResultSet rs, int row) throws SQLException {
        int connector = rs.getInt("connector_id");
        Integer connectorId = rs.wasNull() ? null : connector;
        return new ChargingSession(
                rs.getObject("id", UUID.class),
                rs.getString("station_id"),
                rs.getLong("transaction_id"),
                connectorId,
                rs.getString("id_tag"),
                ChargingSession.Status.valueOf(rs.getString("status")),
                fromDb(rs, "started_at"),
                fromDb(rs, "stopped_at"),
                nullableLong(rs, "meter_start_wh"),
                nullableLong(rs, "meter_stop_wh"),
                nullableLong(rs, "energy_wh"),
                fromDb(rs, "last_energy_at"));
    }
}
