package dev.chargeflow.gateway.redis;

import dev.chargeflow.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * Loads {@code chargeflow.gateway.seed-cards} into Redis at startup (development convenience).
 *
 * <p>When Redis is not reachable yet (on Kubernetes the gateway may start before it), the seeder waits
 * and retries, backing off from 1 s to 30 s, instead of failing the startup. Runners run before the
 * application reports readiness, so the gateway stays live but not ready until the cards are in.
 */
public class CardSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CardSeeder.class);
    private static final Duration FIRST_PAUSE = Duration.ofSeconds(1);
    private static final Duration MAX_PAUSE = Duration.ofSeconds(30);

    /** Sleeps between attempts; replaced in tests. */
    @FunctionalInterface
    interface Pause {
        void pause(Duration duration) throws InterruptedException;
    }

    private final StringRedisTemplate redis;
    private final GatewayProperties properties;
    private final Pause pause;

    public CardSeeder(StringRedisTemplate redis, GatewayProperties properties) {
        this(redis, properties, duration -> Thread.sleep(duration));
    }

    CardSeeder(StringRedisTemplate redis, GatewayProperties properties, Pause pause) {
        this.redis = redis;
        this.properties = properties;
        this.pause = pause;
    }

    @Override
    public void run(ApplicationArguments args) throws InterruptedException {
        if (properties.seedCards().isEmpty()) {
            return;
        }
        Duration next = FIRST_PAUSE;
        while (true) {
            try {
                redis.opsForSet().add(RedisCardRegistry.KEY, properties.seedCards().toArray(String[]::new));
                log.info("Seeded {} known cards into Redis", properties.seedCards().size());
                return;
            } catch (RedisConnectionFailureException | QueryTimeoutException e) {
                log.warn("Redis is not reachable, seeding the cards again in {}: {}", next, e.getMessage());
                pause.pause(next);
                next = next.multipliedBy(2).compareTo(MAX_PAUSE) > 0 ? MAX_PAUSE : next.multipliedBy(2);
            }
        }
    }
}
