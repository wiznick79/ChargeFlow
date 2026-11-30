package dev.chargeflow.gateway.redis;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Optional;

/**
 * Remembers the reply to each processed CALL for a short time, keyed by stationId + uniqueId.
 * A station that re-sends a CALL (after a reconnect or a lost reply) gets the original reply
 * back and nothing is published a second time.
 */
public class DedupeStore {

    private static final String PREFIX = "chargeflow:ocpp:reply:";

    private final StringRedisTemplate redis;
    private final Duration ttl;

    public DedupeStore(StringRedisTemplate redis, Duration ttl) {
        this.redis = redis;
        this.ttl = ttl;
    }

    public Optional<String> findReply(String stationId, String uniqueId) {
        return Optional.ofNullable(redis.opsForValue().get(key(stationId, uniqueId)));
    }

    public void saveReply(String stationId, String uniqueId, String replyFrame) {
        redis.opsForValue().set(key(stationId, uniqueId), replyFrame, ttl);
    }

    private static String key(String stationId, String uniqueId) {
        return PREFIX + stationId + ":" + uniqueId;
    }
}
