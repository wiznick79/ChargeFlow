package dev.chargeflow.session.auth;

import dev.chargeflow.common.StationSecrets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Stores the SHA-256 of the secrets derived from a seed for the demo stations CF-001..CF-00N, so the
 * in-cluster simulator (which derives the same secrets) can authenticate. Runs before
 * {@link StationCredentialSync}, which then publishes the table to Redis. A blank seed turns the
 * feature off. The seed and the derived secrets are never logged.
 */
public class DemoStationSeeder implements ApplicationRunner, Ordered {

    private static final Logger log = LoggerFactory.getLogger(DemoStationSeeder.class);
    private static final int MAX_COUNT = 10;

    private final JdbcClient jdbc;
    private final String seed;
    private final int count;

    public DemoStationSeeder(JdbcClient jdbc, String seed, int count) {
        if (seed != null && !seed.isBlank() && seed.length() < StationSecrets.MIN_SEED_LENGTH) {
            throw new IllegalArgumentException(
                    "chargeflow.demo-stations.seed must be at least " + StationSecrets.MIN_SEED_LENGTH + " characters");
        }
        boolean enabled = seed != null && !seed.isBlank();
        if (enabled && (count < 1 || count > MAX_COUNT)) {
            throw new IllegalArgumentException("chargeflow.demo-stations.count must be between 1 and " + MAX_COUNT);
        }
        this.jdbc = jdbc;
        this.seed = seed == null ? "" : seed;
        this.count = count;
    }

    @Override
    public int getOrder() {
        return 0; // before StationCredentialSync (no order = last)
    }

    @Override
    public void run(ApplicationArguments args) {
        if (seed.isBlank()) {
            return;
        }
        for (int i = 1; i <= count; i++) {
            String stationId = "CF-%03d".formatted(i);
            String hash = StationSecrets.sha256Hex(StationSecrets.derive(seed, stationId));
            jdbc.sql("""
                    INSERT INTO station_credential (station_id, secret_sha256) VALUES (:id, :hash)
                    ON CONFLICT (station_id) DO UPDATE SET secret_sha256 = EXCLUDED.secret_sha256, created_at = now()
                    """).param("id", stationId).param("hash", hash).update();
        }
        log.info("Seeded derived credentials for {} demo stations", count);
    }
}
