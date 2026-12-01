package dev.chargeflow.api.query;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import dev.chargeflow.api.model.AnomalyView;
import dev.chargeflow.api.model.PageResponse;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-only queries on {@code anomaly.anomaly} (owned by anomaly-service). */
public class AnomalyQueries {

    private static final TypeReference<Map<String, Object>> DETAIL = new TypeReference<>() {
    };

    private final JdbcClient jdbc;

    public AnomalyQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Findings newest first by detection time; {@code from} inclusive, {@code to} exclusive. */
    public PageResponse<AnomalyView> find(String rule, Instant from, Instant to, int page, int size) {
        SqlFilter filter = new SqlFilter()
                .equalTo("rule", "rule", rule)
                .atOrAfter("detected_at", "from", from)
                .before("detected_at", "to", to);

        long total = jdbc.sql("SELECT count(*) FROM anomaly.anomaly" + filter.where())
                .params(filter.params()).query(Long.class).single();

        Map<String, Object> params = new HashMap<>(filter.params());
        params.put("limit", size);
        params.put("offset", (long) page * size);
        List<AnomalyView> items = jdbc.sql("SELECT id, session_id, rule, severity, detail::text AS detail, "
                        + "detected_at, explanation FROM anomaly.anomaly" + filter.where()
                        + " ORDER BY detected_at DESC, id LIMIT :limit OFFSET :offset")
                .params(params).query(AnomalyQueries::map).list();
        return PageResponse.of(items, page, size, total);
    }

    private static AnomalyView map(ResultSet rs, int row) throws SQLException {
        return new AnomalyView(rs.getObject("id", UUID.class), rs.getObject("session_id", UUID.class),
                rs.getString("rule"), rs.getString("severity"), detail(rs.getString("detail")),
                SessionQueries.instant(rs, "detected_at"), rs.getString("explanation"));
    }

    private static Map<String, Object> detail(String json) {
        try {
            return ChargeFlowJson.mapper().readValue(json, DETAIL);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored anomaly detail is not valid JSON", e);
        }
    }
}
