package dev.chargeflow.ocpi.query;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The OCPI {@code date_from} (inclusive) / {@code date_to} (exclusive) filter on {@code last_updated}. */
public record DateWindow(Instant from, Instant to) {

    public static final DateWindow ALL = new DateWindow(null, null);

    /** SQL conditions on {@code column}, bound as {@code :dateFrom} and {@code :dateTo}; empty when open. */
    List<String> conditions(String column) {
        List<String> conditions = new ArrayList<>();
        if (from != null) {
            conditions.add(column + " >= :dateFrom");
        }
        if (to != null) {
            conditions.add(column + " < :dateTo");
        }
        return conditions;
    }

    Map<String, Object> params() {
        Map<String, Object> params = new HashMap<>();
        if (from != null) {
            params.put("dateFrom", OffsetDateTime.ofInstant(from, ZoneOffset.UTC));
        }
        if (to != null) {
            params.put("dateTo", OffsetDateTime.ofInstant(to, ZoneOffset.UTC));
        }
        return params;
    }

    static String where(List<String> conditions) {
        return conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
    }
}
