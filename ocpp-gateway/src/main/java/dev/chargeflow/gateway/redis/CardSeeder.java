package dev.chargeflow.gateway.redis;

import dev.chargeflow.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Loads {@code chargeflow.gateway.seed-cards} into Redis at startup (development convenience). */
public class CardSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CardSeeder.class);

    private final StringRedisTemplate redis;
    private final GatewayProperties properties;

    public CardSeeder(StringRedisTemplate redis, GatewayProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (properties.seedCards().isEmpty()) {
            return;
        }
        redis.opsForSet().add(RedisCardRegistry.KEY, properties.seedCards().toArray(String[]::new));
        log.info("Seeded {} known cards into Redis", properties.seedCards().size());
    }
}
