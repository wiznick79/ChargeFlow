package dev.chargeflow.session;

import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.common.TransactionCounterScripts;
import dev.chargeflow.session.persistence.SessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;

/**
 * Keeps the Redis transaction id counter ({@link RedisKeys#TRANSACTION_ID}) above the highest transaction
 * id in Postgres, at startup and then on a schedule ({@code SessionSchedulingConfig}, fixed rate: an
 * overlapping seed is harmless because the script only raises). The gateway refuses to issue ids while the
 * key is missing, so a Redis that lost its data cannot hand out an id that is already stored. A seed sets
 * the counter to the stored maximum plus a headroom, which skips ids the gateway issued but whose events are
 * still waiting on Kafka. The counter is only ever raised, never lowered, and session-service is the only
 * writer of the seed.
 */
public class TransactionCounterSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TransactionCounterSeeder.class);
    private static final DefaultRedisScript<Long> RAISE_TO =
            new DefaultRedisScript<>(TransactionCounterScripts.RAISE_TO, Long.class);

    private final SessionRepository sessions;
    private final StringRedisTemplate redis;
    private final long headroom;

    public TransactionCounterSeeder(SessionRepository sessions, StringRedisTemplate redis, long headroom) {
        if (headroom < 0) {
            throw new IllegalArgumentException("headroom must be >= 0");
        }
        this.sessions = sessions;
        this.redis = redis;
        this.headroom = headroom;
    }

    @Override
    public void run(ApplicationArguments args) {
        seed();
    }

    /** Never throws: a failure is logged and the next tick tries again. */
    public void seed() {
        try {
            long max = sessions.maxTransactionId();
            Long wrote = redis.execute(RAISE_TO, List.of(RedisKeys.TRANSACTION_ID), Long.toString(max), Long.toString(headroom));
            if (wrote != null && wrote == 1L) {
                log.info("Transaction id counter raised above the highest stored transaction id {} (headroom {})", max, headroom);
            }
        } catch (RuntimeException e) {
            log.warn("Could not seed the transaction id counter, retrying on the next tick: {}", e.toString());
        }
    }
}
