package dev.chargeflow.api.query;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds an optional WHERE clause from the filters that were actually given. Only fixed SQL
 * fragments are ever appended; user values are always bound parameters. (A conditional clause per
 * filter is used instead of {@code :p IS NULL OR ...} because PostgreSQL cannot infer the type of
 * an untyped null parameter and would also not use the indexes.)
 */
final class SqlFilter {

    private final List<String> conditions = new ArrayList<>();
    private final Map<String, Object> params = new HashMap<>();

    SqlFilter equalTo(String column, String name, String value) {
        if (value != null) {
            conditions.add(column + " = :" + name);
            params.put(name, value);
        }
        return this;
    }

    SqlFilter atOrAfter(String column, String name, Instant value) {
        if (value != null) {
            conditions.add(column + " >= :" + name);
            params.put(name, value.atOffset(ZoneOffset.UTC));
        }
        return this;
    }

    SqlFilter before(String column, String name, Instant value) {
        if (value != null) {
            conditions.add(column + " < :" + name);
            params.put(name, value.atOffset(ZoneOffset.UTC));
        }
        return this;
    }

    String where() {
        return conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
    }

    Map<String, Object> params() {
        return new HashMap<>(params);
    }
}
