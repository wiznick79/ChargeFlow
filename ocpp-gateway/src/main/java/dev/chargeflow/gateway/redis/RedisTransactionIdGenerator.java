package dev.chargeflow.gateway.redis;

import dev.chargeflow.common.TransactionCounterScripts;
import dev.chargeflow.gateway.ocpp.TransactionIdGenerator;
import dev.chargeflow.gateway.ocpp.TransactionIdUnavailableException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;

/**
 * Network-wide unique ids via Redis INCR (atomic, survives gateway restarts and replicas). The key
 * is never created here: if it is missing (not yet seeded from the session database), issuing ids
 * from 1 could collide with existing sessions, so the call fails instead.
 */
public class RedisTransactionIdGenerator implements TransactionIdGenerator {

    public static final String KEY = dev.chargeflow.common.RedisKeys.TRANSACTION_ID;

    private static final DefaultRedisScript<Long> INCREMENT_IF_EXISTS =
            new DefaultRedisScript<>(TransactionCounterScripts.INCREMENT_IF_EXISTS, Long.class);

    private final StringRedisTemplate redis;
    private final Counter unavailable;

    public RedisTransactionIdGenerator(StringRedisTemplate redis, MeterRegistry meters) {
        this.redis = redis;
        // registered eagerly so the series exists at 0 and a first refusal shows up as a change
        this.unavailable = meters.counter("chargeflow.gateway.transaction.id.unavailable");
    }

    @Override
    public long next() {
        Long id = redis.execute(INCREMENT_IF_EXISTS, List.of(KEY));
        if (id == null) {
            unavailable.increment();
            throw new TransactionIdUnavailableException("Transaction id counter is not seeded yet");
        }
        return id;
    }
}
