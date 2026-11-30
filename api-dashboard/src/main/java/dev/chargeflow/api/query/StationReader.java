package dev.chargeflow.api.query;

import dev.chargeflow.api.model.ConnectorView;
import dev.chargeflow.api.model.StationView;
import dev.chargeflow.common.RedisKeys;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the live station state that session-service maintains in Redis (layout: {@link RedisKeys}). */
public class StationReader {

    private static final Pattern CONNECTOR_FIELD = Pattern.compile("connector\\.(\\d+)\\.(status|session|powerW)");

    private final StringRedisTemplate redis;

    public StationReader(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public List<StationView> findAll() {
        Set<String> ids = redis.opsForSet().members(RedisKeys.STATIONS);
        if (ids == null) {
            return List.of();
        }
        return ids.stream().sorted().map(this::load).flatMap(Optional::stream)
                .sorted(Comparator.comparing(StationView::id)).toList();
    }

    public Optional<StationView> find(String stationId) {
        if (!Boolean.TRUE.equals(redis.opsForSet().isMember(RedisKeys.STATIONS, stationId))) {
            return Optional.empty();
        }
        return load(stationId);
    }

    public long countKnown() {
        Long size = redis.opsForSet().size(RedisKeys.STATIONS);
        return size == null ? 0 : size;
    }

    public long countOnline() {
        return findAll().stream().filter(StationView::online).count();
    }

    private Optional<StationView> load(String stationId) {
        Map<Object, Object> hash = redis.opsForHash().entries(RedisKeys.station(stationId));
        boolean online = Boolean.TRUE.equals(redis.hasKey(RedisKeys.stationOnline(stationId)));
        return Optional.of(fromHash(stationId, hash, online));
    }

    /** Pure mapping from the Redis hash to the API view. */
    static StationView fromHash(String stationId, Map<Object, Object> hash, boolean online) {
        Map<Integer, String[]> connectors = new TreeMap<>(); // id -> [status, session, powerW]
        for (Map.Entry<Object, Object> entry : hash.entrySet()) {
            Matcher m = CONNECTOR_FIELD.matcher(String.valueOf(entry.getKey()));
            if (!m.matches() || Integer.parseInt(m.group(1)) == 0) {
                continue; // connector 0 is the station itself
            }
            String[] slot = connectors.computeIfAbsent(Integer.parseInt(m.group(1)), id -> new String[3]);
            switch (m.group(2)) {
                case "status" -> slot[0] = String.valueOf(entry.getValue());
                case "session" -> slot[1] = String.valueOf(entry.getValue());
                case "powerW" -> slot[2] = String.valueOf(entry.getValue());
                default -> { }
            }
        }
        List<ConnectorView> views = new ArrayList<>();
        connectors.forEach((id, s) -> views.add(new ConnectorView(id, s[0], s[1], toInt(s[2]))));

        return new StationView(stationId, online,
                text(hash, "status"), instant(hash, "lastSeen"), instant(hash, "lastHeartbeat"),
                text(hash, "vendor"), text(hash, "model"), text(hash, "firmwareVersion"),
                toInt(text(hash, "latestPowerW")), toLong(text(hash, "latestEnergyWh")),
                text(hash, "activeSessionId"), views);
    }

    private static String text(Map<Object, Object> hash, String field) {
        Object value = hash.get(field);
        return value == null ? null : value.toString();
    }

    private static Instant instant(Map<Object, Object> hash, String field) {
        String value = text(hash, field);
        try {
            return value == null ? null : Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static Integer toInt(String value) {
        try {
            return value == null ? null : Integer.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long toLong(String value) {
        try {
            return value == null ? null : Long.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
