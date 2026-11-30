package dev.chargeflow.session;

import dev.chargeflow.common.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;

/**
 * Publishes the accepted cards of {@code auth_card} (the source of truth) into the Redis set the
 * gateway checks on Authorize/StartTransaction. Runs at startup; the set is swapped atomically.
 * An empty table leaves Redis untouched, so a fresh install does not lock everyone out.
 */
public class CardSync implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CardSync.class);

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;

    public CardSync(JdbcClient jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> accepted = jdbc.sql("SELECT id_tag FROM auth_card WHERE status = 'ACCEPTED'")
                .query(String.class).list();
        if (accepted.isEmpty()) {
            log.info("auth_card has no accepted cards; leaving Redis card set unchanged");
            return;
        }
        String temp = RedisKeys.CARDS + ":sync";
        redis.delete(temp);
        redis.opsForSet().add(temp, accepted.toArray(String[]::new));
        redis.rename(temp, RedisKeys.CARDS);
        log.info("Synced {} accepted cards to Redis", accepted.size());
    }
}
