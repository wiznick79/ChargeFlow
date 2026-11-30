package dev.chargeflow.api.query;

import dev.chargeflow.api.model.CdrView;
import dev.chargeflow.api.model.PageResponse;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-only queries on {@code billing.charge_detail_record} (owned by billing-service). */
public class CdrQueries {

    private static final String COLUMNS = """
            id, session_id, station_id, id_tag, started_at, stopped_at, energy_wh, idle_minutes,
            energy_amount, start_fee, idle_fee, amount, currency, tariff_version, created_at""";

    private final JdbcClient jdbc;

    public CdrQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** CDRs newest first by the time the session ended; {@code from} inclusive, {@code to} exclusive. */
    public PageResponse<CdrView> find(String stationId, Instant from, Instant to, int page, int size) {
        SqlFilter filter = new SqlFilter()
                .equalTo("station_id", "stationId", stationId)
                .atOrAfter("stopped_at", "from", from)
                .before("stopped_at", "to", to);

        long total = jdbc.sql("SELECT count(*) FROM billing.charge_detail_record" + filter.where())
                .params(filter.params()).query(Long.class).single();

        Map<String, Object> params = new HashMap<>(filter.params());
        params.put("limit", size);
        params.put("offset", (long) page * size);
        List<CdrView> items = jdbc.sql("SELECT " + COLUMNS + " FROM billing.charge_detail_record" + filter.where()
                        + " ORDER BY stopped_at DESC, id LIMIT :limit OFFSET :offset")
                .params(params).query(CdrQueries::map).list();
        return PageResponse.of(items, page, size, total);
    }

    private static CdrView map(ResultSet rs, int row) throws SQLException {
        return new CdrView(rs.getObject("id", UUID.class), rs.getObject("session_id", UUID.class),
                rs.getString("station_id"), rs.getString("id_tag"),
                SessionQueries.instant(rs, "started_at"), SessionQueries.instant(rs, "stopped_at"),
                rs.getLong("energy_wh"), rs.getInt("idle_minutes"),
                rs.getBigDecimal("energy_amount"), rs.getBigDecimal("start_fee"), rs.getBigDecimal("idle_fee"),
                rs.getBigDecimal("amount"), rs.getString("currency").trim(), rs.getInt("tariff_version"),
                SessionQueries.instant(rs, "created_at"));
    }
}
