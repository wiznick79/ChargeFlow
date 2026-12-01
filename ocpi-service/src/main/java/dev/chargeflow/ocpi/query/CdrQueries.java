package dev.chargeflow.ocpi.query;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read-only queries on {@code billing.charge_detail_record} (owned by billing-service, read as in ADR
 * 0005). Only CDRs of stations with an {@code ocpi.station_location} row are returned and counted: the
 * filter is in SQL, so {@code X-Total-Count}, {@code offset} and {@code limit} agree (ADR 0012). The
 * connector comes from {@code session.charging_session}.
 */
public class CdrQueries {

    /** @param skippedByStation CDRs in the window that were left out, per station without a location */
    public record CdrPage(List<LocatedCdr> items, long total, Map<String, Long> skippedByStation) {
    }

    public record LocatedCdr(CdrRow cdr, LocationRow location) {
    }

    private static final String FROM = """
             FROM billing.charge_detail_record c
             JOIN ocpi.station_location l ON l.station_id = c.station_id
            """;

    private static final String COLUMNS = """
            c.id, c.session_id, c.station_id, s.connector_id, c.id_tag, c.started_at, c.stopped_at, c.energy_wh,
            c.idle_minutes, c.energy_amount, c.start_fee, c.idle_fee, c.amount, c.currency, c.created_at,
            l.station_id AS loc_station_id, l.name AS loc_name, l.address AS loc_address, l.city AS loc_city,
            l.postal_code AS loc_postal_code, l.country AS loc_country, l.latitude AS loc_latitude,
            l.longitude AS loc_longitude, l.time_zone AS loc_time_zone, l.last_updated AS loc_last_updated
            """;

    private final JdbcClient jdbc;

    public CdrQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Count, page and skipped CDRs from one snapshot; oldest first by {@code created_at} (= last_updated). */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CdrPage find(DateWindow window, int offset, int limit) {
        String where = DateWindow.where(window.conditions("c.created_at"));
        long total = jdbc.sql("SELECT count(*)" + FROM + where).params(window.params()).query(Long.class).single();

        Map<String, Object> params = new HashMap<>(window.params());
        params.put("limit", limit);
        params.put("offset", offset);
        List<LocatedCdr> items = jdbc.sql("SELECT " + COLUMNS + FROM
                        + " LEFT JOIN session.charging_session s ON s.id = c.session_id" + where
                        + " ORDER BY c.created_at, c.id LIMIT :limit OFFSET :offset")
                .params(params).query(CdrQueries::map).list();

        List<String> skipConditions = new ArrayList<>(window.conditions("c.created_at"));
        skipConditions.add("NOT EXISTS (SELECT 1 FROM ocpi.station_location l WHERE l.station_id = c.station_id)");
        Map<String, Long> skipped = new LinkedHashMap<>();
        jdbc.sql("SELECT c.station_id, count(*) AS n FROM billing.charge_detail_record c"
                        + DateWindow.where(skipConditions) + " GROUP BY c.station_id ORDER BY c.station_id")
                .params(window.params())
                .query((rs, n) -> Map.entry(rs.getString("station_id"), rs.getLong("n"))).list()
                .forEach(e -> skipped.put(e.getKey(), e.getValue()));
        return new CdrPage(items, total, skipped);
    }

    private static LocatedCdr map(ResultSet rs, int row) throws SQLException {
        Integer connectorId = rs.getObject("connector_id", Integer.class);
        CdrRow cdr = new CdrRow(rs.getObject("id", UUID.class), rs.getObject("session_id", UUID.class),
                rs.getString("station_id"), connectorId, rs.getString("id_tag"),
                LocationRow.instant(rs, "started_at"), LocationRow.instant(rs, "stopped_at"),
                rs.getLong("energy_wh"), rs.getInt("idle_minutes"), rs.getBigDecimal("energy_amount"),
                rs.getBigDecimal("start_fee"), rs.getBigDecimal("idle_fee"), rs.getBigDecimal("amount"),
                LocationRow.trim(rs.getString("currency")), LocationRow.instant(rs, "created_at"));
        return new LocatedCdr(cdr, LocationRow.map(rs, "loc_"));
    }
}
