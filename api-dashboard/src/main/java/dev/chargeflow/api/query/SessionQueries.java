package dev.chargeflow.api.query;

import dev.chargeflow.api.model.PageResponse;
import dev.chargeflow.api.model.SessionView;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-only queries on {@code session.charging_session} (owned by session-service). */
public class SessionQueries {

    private static final String COLUMNS = """
            id, station_id, transaction_id, connector_id, id_tag, status,
            started_at, stopped_at, meter_start_wh, meter_stop_wh, energy_wh""";

    private final JdbcClient jdbc;

    public SessionQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Sessions newest first. {@code from}/{@code to} bound the start time ({@code from} inclusive,
     * {@code to} exclusive); sessions whose start was never seen (INCOMPLETE) sort last and only
     * appear when no time filter is given.
     */
    public PageResponse<SessionView> find(String stationId, Instant from, Instant to, int page, int size) {
        SqlFilter filter = new SqlFilter()
                .equalTo("station_id", "stationId", stationId)
                .atOrAfter("started_at", "from", from)
                .before("started_at", "to", to);

        long total = jdbc.sql("SELECT count(*) FROM session.charging_session" + filter.where())
                .params(filter.params()).query(Long.class).single();

        Map<String, Object> params = new HashMap<>(filter.params());
        params.put("limit", size);
        params.put("offset", (long) page * size);
        List<SessionView> items = jdbc.sql("SELECT " + COLUMNS + " FROM session.charging_session" + filter.where()
                        + " ORDER BY started_at DESC NULLS LAST, id LIMIT :limit OFFSET :offset")
                .params(params).query(SessionQueries::map).list();
        return PageResponse.of(items, page, size, total);
    }

    public List<SessionView> findActive(String stationId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM session.charging_session"
                        + " WHERE station_id = :stationId AND status = 'ACTIVE' ORDER BY started_at DESC")
                .param("stationId", stationId).query(SessionQueries::map).list();
    }

    private static SessionView map(ResultSet rs, int row) throws SQLException {
        int connector = rs.getInt("connector_id");
        Integer connectorId = rs.wasNull() ? null : connector;
        return new SessionView(rs.getObject("id", UUID.class), rs.getString("station_id"),
                rs.getLong("transaction_id"), connectorId, rs.getString("id_tag"), rs.getString("status"),
                instant(rs, "started_at"), instant(rs, "stopped_at"),
                nullableLong(rs, "meter_start_wh"), nullableLong(rs, "meter_stop_wh"),
                nullableLong(rs, "energy_wh"));
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
