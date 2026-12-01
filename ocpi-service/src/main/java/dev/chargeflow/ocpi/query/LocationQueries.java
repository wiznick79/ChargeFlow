package dev.chargeflow.ocpi.query;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Queries on {@code ocpi.station_location}, the one table this service owns (ADR 0012). */
public class LocationQueries {

    private final JdbcClient jdbc;

    public LocationQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Oldest change first, so a client can page through and continue later from the last {@code last_updated}. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<LocationRow> find(DateWindow window, int offset, int limit) {
        String where = DateWindow.where(window.conditions("last_updated"));
        long total = jdbc.sql("SELECT count(*) FROM ocpi.station_location" + where)
                .params(window.params()).query(Long.class).single();
        Map<String, Object> params = new HashMap<>(window.params());
        params.put("limit", limit);
        params.put("offset", offset);
        List<LocationRow> rows = jdbc.sql("SELECT " + LocationRow.COLUMNS + " FROM ocpi.station_location" + where
                        + " ORDER BY last_updated, station_id LIMIT :limit OFFSET :offset")
                .params(params).query((rs, n) -> LocationRow.map(rs, "")).list();
        return new Page<>(rows, total);
    }

    @Transactional(readOnly = true)
    public Optional<LocationRow> findById(String stationId) {
        return jdbc.sql("SELECT " + LocationRow.COLUMNS + " FROM ocpi.station_location WHERE station_id = :id")
                .param("id", stationId).query((rs, n) -> LocationRow.map(rs, "")).optional();
    }
}
