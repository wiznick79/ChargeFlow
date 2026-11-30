package dev.chargeflow.gateway.redis;

import dev.chargeflow.gateway.ocpp.CardRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;

public class RedisCardRegistry implements CardRegistry {

    public static final String KEY = dev.chargeflow.common.RedisKeys.CARDS;

    private final StringRedisTemplate redis;

    public RedisCardRegistry(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public boolean isKnown(String idTag) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(KEY, idTag));
    }
}
