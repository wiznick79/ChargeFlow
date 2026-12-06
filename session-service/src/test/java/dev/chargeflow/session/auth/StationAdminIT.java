package dev.chargeflow.session.auth;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import dev.chargeflow.common.RedisKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Station credentials: PUT /admin/stations/{id}/credential against real Postgres and Redis. */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class StationAdminIT {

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
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    StationCredentialSync sync;

    private final ObjectMapper mapper = new ObjectMapper();

    private static String sha256Hex(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private String issue(String stationId) throws Exception {
        String body = mvc.perform(put("/admin/stations/" + stationId + "/credential"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode json = mapper.readTree(body);
        assertThat(json.get("stationId").asString()).isEqualTo(stationId);
        return json.get("secret").asString();
    }

    private String storedHash(String stationId) {
        return jdbc.sql("SELECT secret_sha256 FROM station_credential WHERE station_id = :id")
                .param("id", stationId).query(String.class).single();
    }

    @Test
    void putStoresOnlyTheHashAndPublishesItToRedis(CapturedOutput output) throws Exception {
        String secret = issue("CF-301");

        assertThat(secret).matches("[A-Za-z0-9_-]{43}"); // 32 bytes, base64url, no padding
        assertThat(storedHash("CF-301")).isEqualTo(sha256Hex(secret));
        assertThat(redis.opsForHash().get(RedisKeys.STATION_SECRETS, "CF-301")).isEqualTo(sha256Hex(secret));

        // the secret appears nowhere in the table
        Integer rowsContainingSecret = jdbc.sql("SELECT count(*) FROM station_credential WHERE station_id = :s "
                        + "OR secret_sha256 = :s").param("s", secret).query(Integer.class).single();
        assertThat(rowsContainingSecret).isZero();
        // ... nor in the logs
        assertThat(output.getAll()).doesNotContain(secret);
    }

    @Test
    void secondPutRotatesTheSecret() throws Exception {
        String first = issue("CF-302");
        String second = issue("CF-302");

        assertThat(second).isNotEqualTo(first);
        assertThat(storedHash("CF-302")).isEqualTo(sha256Hex(second)).isNotEqualTo(sha256Hex(first));
        assertThat(redis.opsForHash().get(RedisKeys.STATION_SECRETS, "CF-302")).isEqualTo(sha256Hex(second));
        Integer rows = jdbc.sql("SELECT count(*) FROM station_credential WHERE station_id = 'CF-302'")
                .query(Integer.class).single();
        assertThat(rows).isEqualTo(1);
    }

    @Test
    void invalidStationIdIsRejected() throws Exception {
        mvc.perform(put("/admin/stations/bad%20id/credential")).andExpect(status().isBadRequest());
    }

    @Test
    void emptyTableLeavesAnExistingRedisHashUntouched() throws Exception {
        jdbc.sql("DELETE FROM station_credential").update();
        redis.opsForHash().put(RedisKeys.STATION_SECRETS, "CF-399", "a".repeat(64));

        sync.run(new DefaultApplicationArguments());

        assertThat(redis.opsForHash().get(RedisKeys.STATION_SECRETS, "CF-399")).isEqualTo("a".repeat(64));
    }

    @Test
    void startupSyncRebuildsTheRedisHashFromTheTable() throws Exception {
        String secret = issue("CF-303");
        redis.delete(RedisKeys.STATION_SECRETS);

        sync.run(new DefaultApplicationArguments());

        assertThat(redis.opsForHash().get(RedisKeys.STATION_SECRETS, "CF-303")).isEqualTo(sha256Hex(secret));
    }
}
