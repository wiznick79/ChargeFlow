package dev.chargeflow.session.auth;

import dev.chargeflow.common.RedisKeys;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Creates and rotates station secrets. The table {@code station_credential} is the source of truth
 * and holds only the SHA-256 of the secret; the same hash is written to the Redis hash the gateway
 * reads. The plain secret is returned once and is neither stored nor logged. Secrets are 256-bit
 * random values, so a fast unsalted hash is enough (ADR 0010).
 */
public class StationCredentialService {

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final SecureRandom random = new SecureRandom();

    public StationCredentialService(JdbcClient jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    /** Generates a new secret for the station (replacing any previous one) and returns it. */
    public String issue(String stationId) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String hash = sha256Hex(secret);
        jdbc.sql("""
                INSERT INTO station_credential (station_id, secret_sha256) VALUES (:id, :hash)
                ON CONFLICT (station_id) DO UPDATE SET secret_sha256 = EXCLUDED.secret_sha256, created_at = now()
                """).param("id", stationId).param("hash", hash).update();
        redis.opsForHash().put(RedisKeys.STATION_SECRETS, stationId, hash);
        return secret;
    }

    static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
