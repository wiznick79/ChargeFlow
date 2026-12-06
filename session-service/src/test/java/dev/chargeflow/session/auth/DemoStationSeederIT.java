package dev.chargeflow.session.auth;

import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.common.StationSecrets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Demo-station credentials derived from a seed: DemoStationSeeder against real Postgres and Redis. */
@SpringBootTest
@AutoConfigureMetrics
@AutoConfigureTracing
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class DemoStationSeederIT {

    static final String SEED = "demo-seed-0123456789-abcdefghijklmnopqrstuvwxyz";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&currentSchema=session");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("chargeflow.demo-stations.seed", () -> SEED);
        registry.add("chargeflow.demo-stations.count", () -> "3");
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    StationCredentialService credentials;
    @Autowired
    DemoStationSeeder seeder;
    @Autowired
    StationCredentialSync sync;

    /** Resets the table and the Redis hash to the freshly started state, so test order does not matter. */
    @BeforeEach
    @AfterEach
    void restoreDerivedState() {
        jdbc.sql("DELETE FROM station_credential").update();
        redis.delete(RedisKeys.STATION_SECRETS);
        seeder.run(new DefaultApplicationArguments());
        sync.run(new DefaultApplicationArguments());
    }

    /**
     * The tests above re-run seeder and sync by hand, so they cannot catch a wrong startup order: the
     * seeder must run before the sync, which has no order (Ordered.LOWEST_PRECEDENCE).
     */
    @Test
    void seederRunsBeforeTheCredentialSync() {
        assertThat(seeder.getOrder()).isLessThan(Ordered.LOWEST_PRECEDENCE);
        assertThat(sync).isNotInstanceOf(Ordered.class);
    }

    private String storedHash(String stationId) {
        return jdbc.sql("SELECT secret_sha256 FROM station_credential WHERE station_id = :id")
                .param("id", stationId).query(String.class).single();
    }

    private static String expected(String id) {
        return StationSecrets.sha256Hex(StationSecrets.derive(SEED, id));
    }

    @Test
    void seedsOneRowPerStationWithTheDerivedHash() {
        for (String id : new String[] {"CF-001", "CF-002", "CF-003"}) {
            assertThat(storedHash(id).trim()).isEqualTo(expected(id));
            assertThat(redis.opsForHash().get(RedisKeys.STATION_SECRETS, id)).isEqualTo(expected(id));
        }
        Integer others = jdbc.sql("SELECT count(*) FROM station_credential WHERE station_id = 'CF-004'")
                .query(Integer.class).single();
        assertThat(others).isZero();
    }

    @Test
    void blankSeedWritesNothing() throws Exception {
        jdbc.sql("DELETE FROM station_credential WHERE station_id = 'CF-001'").update();

        new DemoStationSeeder(jdbc, "", 3).run(new DefaultApplicationArguments());

        Integer rows = jdbc.sql("SELECT count(*) FROM station_credential WHERE station_id = 'CF-001'")
                .query(Integer.class).single();
        assertThat(rows).isZero();
    }

    @Test
    void runningTwiceKeepsOneRowEach() throws Exception {
        seeder.run(new DefaultApplicationArguments());
        seeder.run(new DefaultApplicationArguments());

        Integer rows = jdbc.sql("SELECT count(*) FROM station_credential WHERE station_id IN ('CF-001','CF-002','CF-003')")
                .query(Integer.class).single();
        assertThat(rows).isEqualTo(3);
    }

    @Test
    void restartRestoresARotatedCredential() throws Exception {
        credentials.issue("CF-001");
        assertThat(storedHash("CF-001").trim()).isNotEqualTo(expected("CF-001"));

        seeder.run(new DefaultApplicationArguments());

        assertThat(storedHash("CF-001").trim()).isEqualTo(expected("CF-001"));
    }

    @Test
    void logsContainNeitherSeedNorSecret(CapturedOutput output) throws Exception {
        seeder.run(new DefaultApplicationArguments());

        assertThat(output.getAll())
                .doesNotContain(SEED)
                .doesNotContain(StationSecrets.derive(SEED, "CF-001"))
                .doesNotContain(expected("CF-001"));
    }

    @Test
    void shortSeedFailsFast() {
        assertThatThrownBy(() -> new DemoStationSeeder(jdbc, "short-seed", 3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("short-seed");
    }

    @Test
    void countOutOfRangeFails() {
        assertThatThrownBy(() -> new DemoStationSeeder(jdbc, SEED, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DemoStationSeeder(jdbc, SEED, 11)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void blankSeedIgnoresCount() {
        new DemoStationSeeder(jdbc, "", 0);
        new DemoStationSeeder(jdbc, "  ", 99);
    }
}
