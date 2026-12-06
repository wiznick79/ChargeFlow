package dev.chargeflow.common.json;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The one place that defines how ChargeFlow events are (de)serialized (Jackson 3).
 * Unknown properties are ignored so older consumers survive additive schema changes.
 * <p>
 * Two Jackson 3 defaults are switched back to their Jackson 2 values so the wire format and the
 * tolerance for older events stay as they were: properties keep declaration order (not alphabetical),
 * and an absent or null primitive reads as its default (0) instead of failing.
 */
public final class ChargeFlowJson {

    private static final JsonMapper MAPPER = create();

    /** Shared, thread-safe, immutable mapper. */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /** A fresh mapper with the ChargeFlow configuration; customize it with {@code rebuild()}. */
    public static JsonMapper create() {
        return JsonMapper.builder()
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS) // ISO-8601 (already the Jackson 3 default)
                .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS) // OCPP has empty payloads: {}
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .build();
    }

    private ChargeFlowJson() {
    }
}
