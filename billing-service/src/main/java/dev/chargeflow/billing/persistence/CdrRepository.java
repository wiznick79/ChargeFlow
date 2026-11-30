package dev.chargeflow.billing.persistence;

import dev.chargeflow.billing.domain.Price;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

public class CdrRepository {

    /** Everything stored on a CDR row besides the price breakdown. */
    public record CdrRow(UUID id, UUID sessionId, String stationId, String idTag, Instant startedAt, Instant stoppedAt,
                         long energyWh, Price price, String currency, int tariffVersion, Instant createdAt) {
    }

    private final JdbcClient jdbc;

    public CdrRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the CDR unless one already exists for the session.
     * The unique constraint on {@code session_id} makes this safe against replays and races.
     *
     * @return true if the row was inserted, false if the session had already been billed
     */
    public boolean insertIfAbsent(CdrRow cdr) {
        return jdbc.sql("""
                        INSERT INTO charge_detail_record
                            (id, session_id, station_id, id_tag, started_at, stopped_at, energy_wh, idle_minutes,
                             energy_amount, start_fee, idle_fee, amount, currency, tariff_version, created_at)
                        VALUES
                            (:id, :sessionId, :stationId, :idTag, :startedAt, :stoppedAt, :energyWh, :idleMinutes,
                             :energyAmount, :startFee, :idleFee, :amount, :currency, :tariffVersion, :createdAt)
                        ON CONFLICT (session_id) DO NOTHING""")
                .param("id", cdr.id())
                .param("sessionId", cdr.sessionId())
                .param("stationId", cdr.stationId())
                .param("idTag", cdr.idTag(), java.sql.Types.VARCHAR)
                .param("startedAt", cdr.startedAt().atOffset(ZoneOffset.UTC))
                .param("stoppedAt", cdr.stoppedAt().atOffset(ZoneOffset.UTC))
                .param("energyWh", cdr.energyWh())
                .param("idleMinutes", cdr.price().idleMinutes())
                .param("energyAmount", cdr.price().energyAmount())
                .param("startFee", cdr.price().startFee())
                .param("idleFee", cdr.price().idleFee())
                .param("amount", cdr.price().total())
                .param("currency", cdr.currency())
                .param("tariffVersion", cdr.tariffVersion())
                .param("createdAt", cdr.createdAt().atOffset(ZoneOffset.UTC))
                .update() == 1;
    }
}
