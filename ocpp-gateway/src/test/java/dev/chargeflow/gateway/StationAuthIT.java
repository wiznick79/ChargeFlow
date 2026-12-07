package dev.chargeflow.gateway;

import tools.jackson.databind.JsonNode;
import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Gateway with {@code chargeflow.gateway.station-auth.enabled=true}: Basic credentials checked against Redis. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMetrics
@AutoConfigureTracing
@Testcontainers
class StationAuthIT {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("chargeflow.gateway.seed-cards", () -> "CARD-OK");
        registry.add("chargeflow.gateway.station-auth.enabled", () -> "true");
    }

    @LocalServerPort
    int port;

    @Autowired
    StringRedisTemplate redis;

    /** In a deployment session-service seeds the counter; the gateway refuses ids until it exists. */
    @org.junit.jupiter.api.BeforeEach
    void seedTransactionCounter() {
        redis.opsForValue().setIfAbsent(RedisKeys.TRANSACTION_ID, "0");
    }

    private static String sha256Hex(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static JsonNode json(String frame) throws Exception {
        return ChargeFlowJson.mapper().readTree(frame);
    }

    @Test
    void stationWithTheRightSecretCompletesASession() throws Exception {
        redis.opsForHash().put(RedisKeys.STATION_SECRETS, "CF-201", sha256Hex("good-secret"));
        try (var client = OcppTestClient.connect(port, "CF-201", "good-secret")) {
            client.send("[2,\"b1\",\"BootNotification\",{\"chargePointVendor\":\"Acme\",\"chargePointModel\":\"AC22\"}]");
            assertThat(json(client.next()).get(2).get("status").asString()).isEqualTo("Accepted");

            client.send("[2,\"a1\",\"Authorize\",{\"idTag\":\"CARD-OK\"}]");
            assertThat(json(client.next()).get(2).at("/idTagInfo/status").asString()).isEqualTo("Accepted");

            client.send("[2,\"t1\",\"StartTransaction\",{\"connectorId\":1,\"idTag\":\"CARD-OK\",\"meterStart\":1000,\"timestamp\":\"2026-03-01T10:00:00Z\"}]");
            long txId = json(client.next()).get(2).get("transactionId").asLong();

            client.send("[2,\"x1\",\"StopTransaction\",{\"transactionId\":" + txId + ",\"meterStop\":2200,\"timestamp\":\"2026-03-01T10:10:00Z\"}]");
            assertThat(json(client.next()).get(0).asInt()).isEqualTo(3);
        }
    }

    @Test
    void wrongSecretIsRejectedWith401() throws Exception {
        redis.opsForHash().put(RedisKeys.STATION_SECRETS, "CF-202", sha256Hex("good-secret"));
        assertThatThrownBy(() -> OcppTestClient.connect(port, "CF-202", "bad-secret"))
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(WebSocketHandshakeException.class)
                .satisfies(e -> assertThat(((WebSocketHandshakeException) e.getCause()).getResponse().statusCode())
                        .isEqualTo(401));
    }

    @Test
    void connectionWithoutCredentialsIsRejectedWith401() {
        assertThatThrownBy(() -> OcppTestClient.connect(port, "CF-203"))
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(WebSocketHandshakeException.class)
                .satisfies(e -> assertThat(((WebSocketHandshakeException) e.getCause()).getResponse().statusCode())
                        .isEqualTo(401));
    }
}
