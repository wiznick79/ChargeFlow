package dev.chargeflow.session.auth;

import dev.chargeflow.common.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.HashMap;
import java.util.Map;

/**
 * Publishes the secret hashes of {@code station_credential} (the source of truth) into the Redis
 * hash the gateway checks on every handshake. Runs at startup; the hash is swapped atomically.
 * An empty table leaves Redis untouched (same rule as {@code CardSync}).
 */
public class StationCredentialSync implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StationCredentialSync.class);

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;

    public StationCredentialSync(JdbcClient jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    @Override
    public void run(ApplicationArguments args) {
        Map<String, String> hashes = new HashMap<>();
        jdbc.sql("SELECT station_id, secret_sha256 FROM station_credential")
                .query((rs, n) -> hashes.put(rs.getString(1), rs.getString(2).trim())).list();
        if (hashes.isEmpty()) {
            log.info("station_credential is empty; leaving Redis station secrets unchanged");
            return;
        }
        String temp = RedisKeys.STATION_SECRETS + ":sync";
        redis.delete(temp);
        redis.opsForHash().putAll(temp, hashes);
        redis.rename(temp, RedisKeys.STATION_SECRETS);
        log.info("Synced {} station credentials to Redis", hashes.size());
    }
}
