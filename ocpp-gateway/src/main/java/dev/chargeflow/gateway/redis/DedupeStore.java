package dev.chargeflow.gateway.redis;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Optional;

/**
 * Remembers the reply to each processed CALL for a short time, keyed by stationId + uniqueId.
 * A station that re-sends a CALL (after a reconnect or a lost reply) gets the original reply
 * back and nothing is published a second time.
 *
 * <p>The stored entry also carries a fingerprint of the request. A message that only reuses an old
 * unique id (counters restart when a station reboots) has a different fingerprint, is not a
 * duplicate, and is processed normally.
 */
public class DedupeStore {

    private static final String PREFIX = "chargeflow:ocpp:reply:";
    private static final char SEPARATOR = '\n';

    private final StringRedisTemplate redis;
    private final Duration ttl;

    public DedupeStore(StringRedisTemplate redis, Duration ttl) {
        this.redis = redis;
        this.ttl = ttl;
    }

    /** The stored reply, if this exact request (same fingerprint) was already answered. */
    public Optional<String> findReply(String stationId, String uniqueId, String fingerprint) {
        String stored = redis.opsForValue().get(key(stationId, uniqueId));
        if (stored == null) {
            return Optional.empty();
        }
        int split = stored.indexOf(SEPARATOR);
        if (split < 0 || !stored.substring(0, split).equals(fingerprint)) {
            return Optional.empty();
        }
        return Optional.of(stored.substring(split + 1));
    }

    public void saveReply(String stationId, String uniqueId, String fingerprint, String replyFrame) {
        redis.opsForValue().set(key(stationId, uniqueId), fingerprint + SEPARATOR + replyFrame, ttl);
    }

    private static String key(String stationId, String uniqueId) {
        return PREFIX + stationId + ":" + uniqueId;
    }
}
