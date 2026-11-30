package dev.chargeflow.session.live;

import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.common.event.MeterValuesReceived;
import dev.chargeflow.common.event.StationBooted;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.event.StationHeartbeat;
import dev.chargeflow.common.event.StationStatusChanged;
import dev.chargeflow.common.event.TransactionStarted;
import dev.chargeflow.common.event.TransactionStopped;
import dev.chargeflow.session.domain.ChargingSession;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Live view of each station in Redis, for fast reads by the API.
 *
 * <p>Hash {@code chargeflow:station:{id}}: {@code status} (station level, connector 0),
 * {@code lastHeartbeat}, {@code lastSeen}, {@code activeSessionId}, {@code latestPowerW},
 * {@code latestEnergyWh}, boot info, and per connector {@code connector.N.status},
 * {@code connector.N.session}, {@code connector.N.powerW}.
 *
 * <p>The separate key {@code chargeflow:station:{id}:online} has a TTL and is refreshed by every
 * message from the station; when it expires the station is considered offline.
 *
 * <p>This is a cache: the hash is a derived view and may briefly lag the database.
 */
public class LiveStationState {

    private final StringRedisTemplate redis;
    private final Duration onlineTtl;

    public LiveStationState(StringRedisTemplate redis, Duration onlineTtl) {
        this.redis = redis;
        this.onlineTtl = onlineTtl;
    }

    /** @param session the session the event belongs to, or null if there is none */
    public void apply(StationEvent event, ChargingSession session) {
        String key = RedisKeys.station(event.stationId());
        Map<String, String> fields = new HashMap<>();
        fields.put("lastSeen", event.receivedAt().toString());

        switch (event) {
            case StationBooted e -> {
                fields.put("vendor", e.vendor());
                fields.put("model", e.model());
                putIfPresent(fields, "firmwareVersion", e.firmwareVersion());
                fields.put("bootedAt", e.occurredAt().toString());
            }
            case StationHeartbeat e -> fields.put("lastHeartbeat", e.receivedAt().toString());
            case StationStatusChanged e -> {
                fields.put("connector." + e.connectorId() + ".status", e.status().name());
                if (e.connectorId() == 0) {
                    fields.put("status", e.status().name());
                }
            }
            case TransactionStarted e -> {
                if (session != null) {
                    fields.put("connector." + e.connectorId() + ".session", session.id().toString());
                    fields.put("activeSessionId", session.id().toString());
                }
            }
            case MeterValuesReceived e -> {
                fields.put("latestEnergyWh", Long.toString(e.energyWh()));
                if (e.powerW() != null) {
                    fields.put("latestPowerW", e.powerW().toString());
                    fields.put("connector." + e.connectorId() + ".powerW", e.powerW().toString());
                }
            }
            case TransactionStopped e -> stopped(key, fields, session);
        }

        redis.opsForHash().putAll(key, fields);
        redis.opsForSet().add(RedisKeys.STATIONS, event.stationId());
        redis.opsForValue().set(RedisKeys.stationOnline(event.stationId()), "1", onlineTtl);
    }

    private void stopped(String key, Map<String, String> fields, ChargingSession session) {
        fields.put("latestPowerW", "0");
        if (session == null) {
            return;
        }
        if (session.connectorId() != null) {
            redis.opsForHash().delete(key, "connector." + session.connectorId() + ".session");
            fields.put("connector." + session.connectorId() + ".powerW", "0");
        }
        Object current = redis.opsForHash().get(key, "activeSessionId");
        if (session.id().toString().equals(current)) {
            redis.opsForHash().delete(key, "activeSessionId");
        }
    }

    private static void putIfPresent(Map<String, String> fields, String name, String value) {
        if (value != null) {
            fields.put(name, value);
        }
    }
}
