package dev.chargeflow.session.auth;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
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

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.emptyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Token protection of /admin/**, configured through the env-style names that application.yml maps
 * (AUTH_ENABLED, AUTH_TOKENS_0_*, AUTH_TOKENS_1_*), so the yml mapping itself is exercised.
 */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@Testcontainers
class StationAdminAuthIT {

    private static final String ADMIN_TOKEN = "admin-token-for-test";
    private static final String READ_TOKEN = "read-token-for-test";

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
        registry.add("AUTH_ENABLED", () -> "true");
        registry.add("AUTH_TOKENS_0_NAME", () -> "ops");
        registry.add("AUTH_TOKENS_0_SHA256", () -> sha256Hex(ADMIN_TOKEN));
        registry.add("AUTH_TOKENS_0_ROLES", () -> "admin");
        registry.add("AUTH_TOKENS_1_NAME", () -> "viewer");
        registry.add("AUTH_TOKENS_1_SHA256", () -> sha256Hex(READ_TOKEN));
        registry.add("AUTH_TOKENS_1_ROLES", () -> "read");
    }

    @Autowired
    MockMvc mvc;

    private static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void putWithoutTokenIs401() throws Exception {
        mvc.perform(put("/admin/stations/CF-401/credential")).andExpect(status().isUnauthorized());
    }

    @Test
    void putWithReadOnlyTokenIs403() throws Exception {
        mvc.perform(put("/admin/stations/CF-402/credential").header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isForbidden());
    }

    @Test
    void putWithAdminTokenIs200AndReturnsTheSecret() throws Exception {
        mvc.perform(put("/admin/stations/CF-403/credential").header("Authorization", "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stationId").value("CF-403"))
                .andExpect(jsonPath("$.secret", not(emptyString())));
    }

    @Test
    void cardPutWithoutTokenIs401AndWithReadTokenIs403() throws Exception {
        String body = "{\"status\":\"ACCEPTED\",\"monthlyLimit\":10.00,\"currency\":\"EUR\"}";
        mvc.perform(put("/admin/cards/CARD-AUTH").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(put("/admin/cards/CARD-AUTH").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isForbidden());
        mvc.perform(get("/admin/cards").header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isOk());
        mvc.perform(put("/admin/cards/CARD-AUTH").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Authorization", "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk());
    }

    @Test
    void livenessProbeIsOpen() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    }
}
