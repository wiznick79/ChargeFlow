package dev.chargeflow.gateway;

import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import tools.jackson.databind.JsonNode;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.MeterValuesReceived;
import dev.chargeflow.common.event.StationBooted;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.event.StationHeartbeat;
import dev.chargeflow.common.event.StationStatusChanged;
import dev.chargeflow.common.event.TransactionStarted;
import dev.chargeflow.common.event.TransactionStopped;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** gateway → Kafka: a real WebSocket station against the real app with Kafka and Redis containers. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMetrics
@AutoConfigureTracing
@Testcontainers
class OcppGatewayIT {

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
    }

    @LocalServerPort
    int port;

    @Autowired
    org.springframework.data.redis.core.StringRedisTemplate redis;

    /** In a deployment session-service seeds the counter; the gateway refuses ids until it exists. */
    @org.junit.jupiter.api.BeforeEach
    void seedTransactionCounter() {
        redis.opsForValue().setIfAbsent(dev.chargeflow.common.RedisKeys.TRANSACTION_ID, "0");
    }

    private static KafkaConsumer<String, String> consumer;
    private static final List<ConsumerRecord<String, String>> ALL = new ArrayList<>();

    @BeforeAll
    static void startConsumer() {
        consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-" + System.nanoTime(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
        consumer.subscribe(List.of(Topics.STATION_EVENTS));
    }

    @AfterAll
    static void stopConsumer() {
        consumer.close();
    }

    /** Polls Kafka until {@code expected} events keyed by {@code stationId} have arrived. */
    private static List<StationEvent> awaitEvents(String stationId, int expected) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            consumer.poll(Duration.ofMillis(200)).forEach(ALL::add);
            assertThat(eventsOf(stationId)).hasSize(expected);
        });
        return eventsOf(stationId);
    }

    private static List<StationEvent> eventsOf(String stationId) {
        return ALL.stream()
                .filter(r -> stationId.equals(r.key()))
                .map(r -> {
                    try {
                        return ChargeFlowJson.mapper().readValue(r.value(), StationEvent.class);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                })
                .toList();
    }

    private static JsonNode json(String frame) throws Exception {
        return ChargeFlowJson.mapper().readTree(frame);
    }

    @Test
    void prometheusEndpointExposesGatewayMetrics() throws Exception {
        var response = java.net.http.HttpClient.newHttpClient().send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/actuator/prometheus")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("chargeflow_gateway_stations_connected");
    }

    @Test
    void fullChargingSessionIsAnsweredAndPublishedInOrder() throws Exception {
        String station = "CF-101";
        try (var client = OcppTestClient.connect(port, station)) {
            client.send("[2,\"b1\",\"BootNotification\",{\"chargePointVendor\":\"Acme\",\"chargePointModel\":\"AC22\"}]");
            JsonNode boot = json(client.next());
            assertThat(boot.get(0).asInt()).isEqualTo(3);
            assertThat(boot.get(1).asString()).isEqualTo("b1");
            assertThat(boot.get(2).get("status").asString()).isEqualTo("Accepted");

            client.send("[2,\"s1\",\"StatusNotification\",{\"connectorId\":1,\"errorCode\":\"NoError\",\"status\":\"Preparing\"}]");
            assertThat(json(client.next()).get(0).asInt()).isEqualTo(3);

            client.send("[2,\"a1\",\"Authorize\",{\"idTag\":\"CARD-OK\"}]");
            assertThat(json(client.next()).get(2).at("/idTagInfo/status").asString()).isEqualTo("Accepted");

            client.send("[2,\"t1\",\"StartTransaction\",{\"connectorId\":1,\"idTag\":\"CARD-OK\",\"meterStart\":1000,\"timestamp\":\"2026-03-01T10:00:00Z\"}]");
            long txId = json(client.next()).get(2).get("transactionId").asLong();

            client.send("[2,\"m1\",\"MeterValues\",{\"connectorId\":1,\"transactionId\":" + txId + ",\"meterValue\":[{\"timestamp\":\"2026-03-01T10:05:00Z\",\"sampledValue\":[{\"value\":\"1600\"},{\"value\":\"7200\",\"measurand\":\"Power.Active.Import\"}]}]}]");
            assertThat(json(client.next()).get(0).asInt()).isEqualTo(3);

            client.send("[2,\"x1\",\"StopTransaction\",{\"transactionId\":" + txId + ",\"meterStop\":2200,\"timestamp\":\"2026-03-01T10:10:00Z\"}]");
            assertThat(json(client.next()).get(0).asInt()).isEqualTo(3);

            client.send("[2,\"h1\",\"Heartbeat\",{}]");
            assertThat(json(client.next()).get(2).has("currentTime")).isTrue();

            // Authorize publishes nothing: boot, status, start, meter, stop, heartbeat.
            List<StationEvent> events = awaitEvents(station, 6);
            assertThat(events).extracting(e -> e.getClass().getSimpleName()).containsExactly(
                    "StationBooted", "StationStatusChanged", "TransactionStarted",
                    "MeterValuesReceived", "TransactionStopped", "StationHeartbeat");
            assertThat(events.get(0)).isInstanceOf(StationBooted.class);
            assertThat(events.get(1)).isInstanceOf(StationStatusChanged.class);
            var started = (TransactionStarted) events.get(2);
            assertThat(started.transactionId()).isEqualTo(txId);
            assertThat(started.meterStartWh()).isEqualTo(1000);
            var meter = (MeterValuesReceived) events.get(3);
            assertThat(meter.energyWh()).isEqualTo(1600);
            assertThat(meter.powerW()).isEqualTo(7200);
            var stopped = (TransactionStopped) events.get(4);
            assertThat(stopped.transactionId()).isEqualTo(txId);
            assertThat(stopped.meterStopWh()).isEqualTo(2200);
            assertThat(events.get(5)).isInstanceOf(StationHeartbeat.class);
        }
    }

    @Test
    void unknownStationIsRejectedAtHandshake() {
        assertThatThrownBy(() -> OcppTestClient.connect(port, "UNKNOWN-1"))
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(WebSocketHandshakeException.class);
    }

    @Test
    void malformedAndUnsupportedMessagesGetCallErrorAndConnectionStaysOpen() throws Exception {
        try (var client = OcppTestClient.connect(port, "CF-102")) {
            client.send("this is not json");
            JsonNode garbage = json(client.next());
            assertThat(garbage.get(0).asInt()).isEqualTo(4);
            assertThat(garbage.get(1).asString()).isEqualTo("-1");
            assertThat(garbage.get(2).asString()).isEqualTo("FormationViolation");

            client.send("[2,\"e1\",\"Authorize\",{}]");
            JsonNode invalid = json(client.next());
            assertThat(invalid.get(1).asString()).isEqualTo("e1");
            assertThat(invalid.get(2).asString()).isEqualTo("OccurrenceConstraintViolation");

            client.send("[2,\"e2\",\"ReserveNow\",{}]");
            assertThat(json(client.next()).get(2).asString()).isEqualTo("NotImplemented");

            assertThat(client.isOpen()).isTrue();
            client.send("[2,\"ok\",\"Heartbeat\",{}]");
            assertThat(json(client.next()).get(0).asInt()).isEqualTo(3);
        }
    }

    @Test
    void unknownCardIsInvalid() throws Exception {
        try (var client = OcppTestClient.connect(port, "CF-103")) {
            client.send("[2,\"a1\",\"Authorize\",{\"idTag\":\"CARD-BAD\"}]");
            assertThat(json(client.next()).get(2).at("/idTagInfo/status").asString()).isEqualTo("Invalid");
        }
    }

    @Test
    void resentCallGetsTheSameReplyAndIsPublishedOnlyOnce() throws Exception {
        String station = "CF-104";
        String start = "[2,\"dup-1\",\"StartTransaction\",{\"connectorId\":1,\"idTag\":\"CARD-OK\",\"meterStart\":0,\"timestamp\":\"2026-03-01T10:00:00Z\"}]";
        try (var client = OcppTestClient.connect(port, station)) {
            client.send(start);
            String first = client.next();
            client.send(start);
            String second = client.next();
            client.send("[2,\"after\",\"Heartbeat\",{}]");
            client.next();

            assertThat(second).isEqualTo(first);
        }
        // exactly one TransactionStarted despite the resend, followed by the heartbeat
        List<StationEvent> events = awaitEvents(station, 2);
        assertThat(events).extracting(e -> e.getClass().getSimpleName())
                .containsExactly("TransactionStarted", "StationHeartbeat");
    }

    @Test
    void aRebootedStationReusingUniqueIdsIsNotMistakenForADuplicate() throws Exception {
        String station = "CF-108";
        try (var client = OcppTestClient.connect(port, station)) {
            client.send("[2,\"1\",\"StatusNotification\",{\"connectorId\":1,\"errorCode\":\"NoError\",\"status\":\"Available\"}]");
            client.next();
        }
        try (var client = OcppTestClient.connect(port, station)) { // "rebooted": counter starts at 1 again
            client.send("[2,\"1\",\"StatusNotification\",{\"connectorId\":1,\"errorCode\":\"NoError\",\"status\":\"Charging\"}]");
            client.next();
        }

        List<StationEvent> events = awaitEvents(station, 2);
        assertThat(events).extracting(e -> ((StationStatusChanged) e).status().name())
                .containsExactly("AVAILABLE", "CHARGING");
        assertThat(events.get(0).eventId()).isNotEqualTo(events.get(1).eventId());
    }

    @Test
    void reconnectingStationReplacesTheOldConnectionAndKeepsDedupe() throws Exception {
        String station = "CF-105";
        String boot = "[2,\"boot-1\",\"BootNotification\",{\"chargePointVendor\":\"Acme\",\"chargePointModel\":\"AC22\"}]";
        String firstReply;
        try (var first = OcppTestClient.connect(port, station)) {
            first.send(boot);
            firstReply = first.next();
        }
        try (var second = OcppTestClient.connect(port, station)) {
            second.send(boot); // station did not see the reply and re-sends after reconnecting
            assertThat(second.next()).isEqualTo(firstReply);
        }
        assertThat(awaitEvents(station, 1)).hasSize(1);
    }

    @Test
    void transactionIdsAreUniqueAcrossStations() throws Exception {
        long a;
        long b;
        String start = "[2,\"t\",\"StartTransaction\",{\"connectorId\":1,\"idTag\":\"CARD-OK\",\"meterStart\":0,\"timestamp\":\"2026-03-01T10:00:00Z\"}]";
        try (var c1 = OcppTestClient.connect(port, "CF-106"); var c2 = OcppTestClient.connect(port, "CF-107")) {
            c1.send(start);
            c2.send(start);
            a = json(c1.next()).get(2).get("transactionId").asLong();
            b = json(c2.next()).get(2).get("transactionId").asLong();
        }
        assertThat(a).isNotEqualTo(b);
        assertThat(redis.opsForSet().isMember("chargeflow:cards", "CARD-OK")).isTrue();
    }
}
