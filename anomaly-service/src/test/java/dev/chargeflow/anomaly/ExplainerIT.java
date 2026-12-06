package dev.chargeflow.anomaly;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.SessionCompleted;
import dev.chargeflow.common.json.ChargeFlowJson;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The optional explanation path end to end: Kafka → rules → row → (after commit, on a virtual thread) a
 * call to a local stub of the Messages API → {@code anomaly.explanation}. The real API is never called.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMetrics
@AutoConfigureTracing
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExplainerIT {

    private enum Mode { OK, ERROR, SLOW, MALFORMED, NO_TEXT }

    private static final String ANSWER = "Probably a meter fault. This is only a hint for a human to check.";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));

    private static final HttpServer STUB;
    private static volatile Mode mode = Mode.OK;
    private static final AtomicInteger REQUESTS = new AtomicInteger();
    private static final List<String> BODIES = new CopyOnWriteArrayList<>();
    private static final List<String> KEYS = new CopyOnWriteArrayList<>();

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            STUB.setExecutor(Executors.newCachedThreadPool());
            STUB.createContext("/v1/messages", ExplainerIT::handle);
            STUB.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        REQUESTS.incrementAndGet();
        KEYS.add(String.valueOf(exchange.getRequestHeaders().getFirst("x-api-key")));
        BODIES.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        int status = 200;
        String body = "{\"content\":[{\"type\":\"text\",\"text\":\"" + ANSWER + "\"}]}";
        switch (mode) {
            case ERROR -> {
                status = 500;
                body = "{\"error\":\"overloaded\"}";
            }
            case SLOW -> {
                try {
                    Thread.sleep(4_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            case MALFORMED -> body = "{not json";
            case NO_TEXT -> body = "{\"content\":[{\"type\":\"tool_use\"}]}";
            default -> { }
        }
        try {
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
        } catch (IOException clientGone) {
            // timed out on the client side
        } finally {
            exchange.close();
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&currentSchema=anomaly");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("chargeflow.anomaly.retry.max-elapsed", () -> "2s");
        registry.add("chargeflow.anomaly.explainer.enabled", () -> "true");
        registry.add("chargeflow.anomaly.explainer.api-key", () -> "sk-ant-it-key");
        registry.add("chargeflow.anomaly.explainer.base-url", () -> "http://127.0.0.1:" + STUB.getAddress().getPort());
        registry.add("chargeflow.anomaly.explainer.timeout", () -> "1s");
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    MeterRegistry registry;

    private static final Instant START = Instant.parse("2026-03-01T10:00:00Z");
    private static KafkaProducer<String, String> producer;

    @BeforeAll
    static void startClients() {
        producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
    }

    @AfterAll
    static void stopClients() {
        producer.close();
        STUB.stop(0);
    }

    @BeforeEach
    void reset() {
        mode = Mode.OK;
        REQUESTS.set(0);
        BODIES.clear();
        KEYS.clear();
    }

    // ---- helpers -------------------------------------------------------------------------------

    /** 100 kWh in 10 minutes: 600 kW against the 350 kW limit. */
    private static SessionCompleted implausible(UUID eventId, UUID sessionId, String station, String card) {
        return new SessionCompleted(eventId, sessionId, station, 1, card, START, START.plusSeconds(600),
                START.plusSeconds(600), 100_000, SessionCompleted.CURRENT_VERSION);
    }

    private static SessionCompleted normal(UUID sessionId, String station, String card) {
        return new SessionCompleted(UUID.randomUUID(), sessionId, station, 1, card, START, START.plusSeconds(900),
                START.plusSeconds(480), 3_700, SessionCompleted.CURRENT_VERSION);
    }

    private static void send(SessionCompleted event) throws Exception {
        producer.send(new ProducerRecord<>(Topics.SESSION_COMPLETED, event.sessionId().toString(),
                ChargeFlowJson.mapper().writeValueAsString(event))).get();
    }

    private int count(String sql, Object param) {
        return jdbc.sql(sql).param("p", param).query(Integer.class).single();
    }

    private String explanation(UUID sessionId) {
        return jdbc.sql("SELECT explanation FROM anomaly WHERE session_id = :p").param("p", sessionId)
                .query(String.class).optional().orElse(null);
    }

    private boolean anomalyExists(UUID sessionId) {
        return count("SELECT count(*) FROM anomaly WHERE session_id = :p", sessionId) == 1;
    }

    private boolean seen(UUID sessionId) {
        return count("SELECT count(*) FROM seen_session WHERE session_id = :p", sessionId) == 1;
    }

    private double failures() {
        return registry.get("anomaly.explainer.failures").counter().count();
    }

    /** The group has committed everything that is in the topic: the failed explanation did not hold it back. */
    private void awaitOffsetsCommitted() {
        try (AdminClient admin = AdminClient.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                Map<TopicPartition, OffsetAndMetadata> committed = admin
                        .listConsumerGroupOffsets(Topics.GROUP_ANOMALY_SERVICE)
                        .partitionsToOffsetAndMetadata().get();
                var partitions = committed.keySet().stream().filter(p -> p.topic().equals(Topics.SESSION_COMPLETED))
                        .toList();
                var ends = new java.util.HashMap<TopicPartition, org.apache.kafka.clients.admin.OffsetSpec>();
                for (int p = 0; p < Topics.STATION_EVENTS_PARTITIONS; p++) {
                    ends.put(new TopicPartition(Topics.SESSION_COMPLETED, p),
                            org.apache.kafka.clients.admin.OffsetSpec.latest());
                }
                var end = admin.listOffsets(ends).all().get();
                for (var entry : end.entrySet()) {
                    if (entry.getValue().offset() > 0) {
                        assertThat(partitions).contains(entry.getKey());
                        assertThat(committed.get(entry.getKey()).offset()).isEqualTo(entry.getValue().offset());
                    }
                }
            });
        }
    }

    private void failureLeavesTheConsumerAlone(Mode failing, String station, String card) throws Exception {
        mode = failing;
        double before = failures();
        UUID session = UUID.randomUUID();
        send(implausible(UUID.randomUUID(), session, station, card));

        // the row is there and the consumer is done with the record, whatever the explainer does
        await().atMost(Duration.ofSeconds(30)).until(() -> anomalyExists(session) && seen(session));
        if (failing == Mode.SLOW) {
            // the stub is still sleeping: the call has not failed yet, and nothing waited for it
            assertThat(failures()).isEqualTo(before);
        }
        UUID marker = UUID.randomUUID();
        send(normal(marker, station + "-M", card + "-M"));
        await().atMost(Duration.ofSeconds(30)).until(() -> seen(marker));

        await().atMost(Duration.ofSeconds(15)).until(() -> failures() == before + 1);
        assertThat(REQUESTS).hasValue(1);
        assertThat(explanation(session)).isNull();
        awaitOffsetsCommitted();
    }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    void aNewAnomalyGetsItsExplanationAfterTheConsumePathAndNoIdentifierLeaves() throws Exception {
        UUID session = UUID.randomUUID();
        send(implausible(UUID.randomUUID(), session, "CF-601", "CARD-601"));

        await().atMost(Duration.ofSeconds(30)).until(() -> ANSWER.equals(explanation(session)));
        assertThat(REQUESTS).hasValue(1);
        assertThat(KEYS).containsExactly("sk-ant-it-key");
        assertThat(BODIES.get(0)).contains("IMPLAUSIBLE_POWER").contains("600")
                .doesNotContain("CARD-601").doesNotContain("CF-601").doesNotContain(session.toString());
    }

    @Test
    void aReplayDoesNotCallTheExplainerAgainAndKeepsTheFirstExplanation() throws Exception {
        UUID session = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        send(implausible(eventId, session, "CF-602", "CARD-602"));
        await().atMost(Duration.ofSeconds(30)).until(() -> ANSWER.equals(explanation(session)));

        send(implausible(eventId, session, "CF-602", "CARD-602"));                    // same event id
        send(implausible(UUID.randomUUID(), session, "CF-602", "CARD-602"));          // new event id: ON CONFLICT
        UUID marker = UUID.randomUUID();
        send(normal(marker, "CF-602-M", "CARD-602-M"));
        await().atMost(Duration.ofSeconds(30)).until(() -> seen(marker));
        Thread.sleep(1_500);   // an unwanted call would be on its way by now

        assertThat(REQUESTS).hasValue(1);
        assertThat(explanation(session)).isEqualTo(ANSWER);
    }

    @Test
    void aSessionWithoutAnAnomalyMakesNoCall() throws Exception {
        UUID marker = UUID.randomUUID();
        send(normal(marker, "CF-603", "CARD-603"));
        await().atMost(Duration.ofSeconds(30)).until(() -> seen(marker));
        Thread.sleep(500);
        assertThat(REQUESTS).hasValue(0);
    }

    @Test
    void http500LeavesTheExplanationNullAndTheConsumerRunning() throws Exception {
        failureLeavesTheConsumerAlone(Mode.ERROR, "CF-604", "CARD-604");
    }

    @Test
    void aTimeoutLeavesTheExplanationNullAndNeverDelaysTheConsumer() throws Exception {
        failureLeavesTheConsumerAlone(Mode.SLOW, "CF-605", "CARD-605");
    }

    @Test
    void malformedJsonLeavesTheExplanationNullAndTheConsumerRunning() throws Exception {
        failureLeavesTheConsumerAlone(Mode.MALFORMED, "CF-606", "CARD-606");
    }

    @Test
    void aBodyWithoutATextBlockLeavesTheExplanationNullAndTheConsumerRunning() throws Exception {
        failureLeavesTheConsumerAlone(Mode.NO_TEXT, "CF-607", "CARD-607");
    }
}
