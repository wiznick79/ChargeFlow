package dev.chargeflow.ocpi.query;

import dev.chargeflow.common.RedisKeys;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Collections;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the live connector state that session-service keeps in Redis (layout: {@link RedisKeys}). */
public class LiveStations {

    private static final Pattern CONNECTOR_FIELD = Pattern.compile("connector\\.(\\d+)\\.(\\w+)");

    /**
     * @param online          the station's TTL flag is present
     * @param connectorStatus connector id (1..n) to the stored {@code ConnectorStatus} name, null when
     *                        the connector is known but has no status yet
     */
    public record LiveStation(boolean online, SortedMap<Integer, String> connectorStatus) {

        public static final LiveStation UNKNOWN = new LiveStation(false, Collections.emptySortedMap());
    }

    private final StringRedisTemplate redis;

    public LiveStations(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public LiveStation read(String stationId) {
        Map<Object, Object> hash = redis.opsForHash().entries(RedisKeys.station(stationId));
        boolean online = Boolean.TRUE.equals(redis.hasKey(RedisKeys.stationOnline(stationId)));
        return fromHash(hash, online);
    }

    /** Every connector that appears in a {@code connector.N.*} field, except 0 (the station itself). */
    static LiveStation fromHash(Map<Object, Object> hash, boolean online) {
        SortedMap<Integer, String> connectors = new TreeMap<>();
        for (Map.Entry<Object, Object> entry : hash.entrySet()) {
            Matcher m = CONNECTOR_FIELD.matcher(String.valueOf(entry.getKey()));
            if (!m.matches()) {
                continue;
            }
            int id = Integer.parseInt(m.group(1));
            if (id == 0) {
                continue;
            }
            connectors.putIfAbsent(id, null);
            if ("status".equals(m.group(2))) {
                connectors.put(id, String.valueOf(entry.getValue()));
            }
        }
        return new LiveStation(online, connectors);
    }
}
