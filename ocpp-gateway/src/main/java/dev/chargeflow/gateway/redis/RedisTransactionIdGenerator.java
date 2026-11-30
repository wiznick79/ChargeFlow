package dev.chargeflow.gateway.redis;

import dev.chargeflow.gateway.ocpp.TransactionIdGenerator;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Network-wide unique ids via Redis INCR (atomic, survives gateway restarts and replicas). */
public class RedisTransactionIdGenerator implements TransactionIdGenerator {

    public static final String KEY = dev.chargeflow.common.RedisKeys.TRANSACTION_ID;

    private final StringRedisTemplate redis;

    public RedisTransactionIdGenerator(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public long next() {
        Long id = redis.opsForValue().increment(KEY);
        if (id == null) {
            throw new IllegalStateException("Redis returned no transaction id");
        }
        return id;
    }
}
