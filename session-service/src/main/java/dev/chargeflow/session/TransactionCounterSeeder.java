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
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;

/**
 * Keeps the Redis transaction id counter ({@link RedisKeys#TRANSACTION_ID}) at or above the highest
 * transaction id in Postgres, at startup and then on a schedule. The gateway refuses to issue ids while
 * the key is missing, so a Redis that lost its data cannot hand out an id that is already stored. The
 * counter is only ever raised, never lowered, and session-service is the only writer of the seed.
 */
public class TransactionCounterSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TransactionCounterSeeder.class);
    private static final DefaultRedisScript<Long> RAISE_TO =
            new DefaultRedisScript<>(TransactionCounterScripts.RAISE_TO, Long.class);

    private final SessionRepository sessions;
    private final StringRedisTemplate redis;

    public TransactionCounterSeeder(SessionRepository sessions, StringRedisTemplate redis) {
        this.sessions = sessions;
        this.redis = redis;
    }

    @Override
    public void run(ApplicationArguments args) {
        seed();
    }

    /** Never throws: a failure is logged and the next tick tries again. */
    @Scheduled(fixedDelayString = "${chargeflow.session.counter-seed-interval:60s}")
    public void seed() {
        try {
            long max = sessions.maxTransactionId();
            Long wrote = redis.execute(RAISE_TO, List.of(RedisKeys.TRANSACTION_ID), Long.toString(max));
            if (wrote != null && wrote == 1L) {
                log.info("Transaction id counter set to {} from the highest stored transaction id", max);
            }
        } catch (RuntimeException e) {
            log.warn("Could not seed the transaction id counter, retrying on the next tick: {}", e.toString());
        }
    }
}
