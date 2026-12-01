package dev.chargeflow.gateway.redis;

import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.gateway.ocpp.StationSecretStore;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Optional;

public class RedisStationSecretStore implements StationSecretStore {

    private final StringRedisTemplate redis;

    public RedisStationSecretStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Optional<String> sha256(String stationId) {
        Object value = redis.opsForHash().get(RedisKeys.STATION_SECRETS, stationId);
        return value == null ? Optional.empty() : Optional.of(value.toString());
    }
}
