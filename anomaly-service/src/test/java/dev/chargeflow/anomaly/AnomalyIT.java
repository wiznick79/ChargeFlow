package dev.chargeflow.anomaly;

import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.SessionCompleted;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** session.completed → anomaly-service → anomaly rows in Postgres, on real containers. */
// @Testcontainers is declared first so its containers are stopped after Spring has closed the context.
@Testcontainers
@SpringBootTest
@AutoConfigureObservability
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AnomalyIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&currentSchema=anomaly");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("chargeflow.anomaly.retry.max-elapsed", () -> "2s");
    }

    @Autowired
    JdbcClient jdbc;

    private static final Instant START = Instant.parse("2026-03-01T10:00:00Z");
    private static KafkaProducer<String, String> producer;
    private static TopicProbe dlt;

    @BeforeAll
    static void startClients() {
        producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        dlt = new TopicProbe(KAFKA.getBootstrapServers(), Topics.dlt(Topics.SESSION_COMPLETED));
    }

    @AfterAll
    static void stopClients() {
        producer.close();
        dlt.close();
    }

    // ---- helpers -------------------------------------------------------------------------------

    private static SessionCompleted session(UUID eventId, UUID sessionId, String station, String idTag, Instant started,
                                            Instant chargingEnded, Instant stopped, long energyWh) {
        return new SessionCompleted(eventId, sessionId, station, 1, idTag, started, stopped, chargingEnded, energyWh,
                SessionCompleted.CURRENT_VERSION);
    }

    private static SessionCompleted session(UUID sessionId, String station, String idTag, Instant started,
                                            Instant chargingEnded, Instant stopped, long energyWh) {
        return session(UUID.randomUUID(), sessionId, station, idTag, started, chargingEnded, stopped, energyWh);
    }

    private static void send(SessionCompleted event) throws Exception {
        sendRaw(event.sessionId().toString(), ChargeFlowJson.mapper().writeValueAsString(event));
    }

    private static void sendRaw(String key, String value) throws Exception {
        producer.send(new ProducerRecord<>(Topics.SESSION_COMPLETED, key, value)).get();
    }

    private int count(String sql, Object param) {
        return jdbc.sql(sql).param("p", param).query(Integer.class).single();
    }

    private int anomalies(UUID sessionId) {
        return count("SELECT count(*) FROM anomaly WHERE session_id = :p", sessionId);
    }

    private boolean seen(UUID sessionId) {
        return count("SELECT count(*) FROM seen_session WHERE session_id = :p", sessionId) == 1;
    }

    private void awaitSeen(UUID sessionId) {
        await().atMost(Duration.ofSeconds(30)).until(() -> seen(sessionId));
    }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    void anImplausibleSessionDeliveredTwiceGivesOneAnomalyRow() throws Exception {
        UUID sessionId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        // 100 kWh in 10 minutes = 600 kW, limit 350 kW
        var event = session(eventId, sessionId, "CF-501", "CARD-501", START, START.plusSeconds(600),
                START.plusSeconds(600), 100_000);

        send(event);
        send(event);                                       // exact redelivery: same eventId
        // a replay of the session with a new eventId only meets the UNIQUE (session_id, rule) key
        send(session(UUID.randomUUID(), sessionId, "CF-501", "CARD-501", START, START.plusSeconds(600),
                START.plusSeconds(600), 100_000));
        UUID marker = UUID.randomUUID();                   // same partition order is not guaranteed, so wait on both
        send(session(marker, "CF-501", "CARD-502", START, START.plusSeconds(600), START.plusSeconds(600), 1_000));
        awaitSeen(sessionId);
        awaitSeen(marker);
        await().atMost(Duration.ofSeconds(10)).until(() ->
                count("SELECT count(*) FROM processed_event WHERE event_id = :p", eventId) == 1);
        Thread.sleep(1_500);   // let the redeliveries be consumed

        assertThat(anomalies(sessionId)).isEqualTo(1);
        Map<String, Object> row = jdbc.sql("SELECT * FROM anomaly WHERE session_id = :id").param("id", sessionId)
                .query().singleRow();
        assertThat(row.get("rule")).isEqualTo("IMPLAUSIBLE_POWER");
        assertThat(row.get("severity")).isEqualTo("HIGH");
        assertThat(row.get("explanation")).isNull();
        assertThat(row.get("detail").toString()).contains("\"averagePowerKw\"");
        assertThat(count("SELECT count(*) FROM seen_session WHERE session_id = :p", sessionId)).isEqualTo(1);
        assertThat(anomalies(marker)).isZero();
    }

    @Test
    void thePoisonPayloadGoesToTheDeadLetterTopicAndTheConsumerContinues() throws Exception {
        UUID backwards = UUID.randomUUID();
        UUID after = UUID.randomUUID();
        sendRaw("garbage-key", "{definitely not json");
        // stopped before started: cannot be evaluated no matter how often it is retried
        send(session(backwards, "CF-502", "CARD-503", START, START, START.minusSeconds(60), 1_000));
        // a good implausible session behind the poison ones, on whichever partition
        send(session(after, "CF-502", "CARD-503", START.plusSeconds(7200), START.plusSeconds(7800),
                START.plusSeconds(7800), 100_000));

        await().atMost(Duration.ofSeconds(30)).until(() -> anomalies(after) == 1);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(dlt.matching(r -> "garbage-key".equals(r.key()))).hasSize(1);
            assertThat(dlt.matching(r -> backwards.toString().equals(r.key()))).hasSize(1);
        });
        assertThat(seen(backwards)).isFalse();
        assertThat(anomalies(backwards)).isZero();
    }

    @Test
    void theSameCardAtTwoStationsAtOnceIsFlaggedOnTheLaterArrivalAndNamesTheOtherSession() throws Exception {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        // 7.4 kW sessions, plausible on their own
        send(session(first, "CF-503", "CARD-504", START, START.plusSeconds(1800), START.plusSeconds(1800), 3_700));
        awaitSeen(first);
        send(session(second, "CF-504", "CARD-504", START.plusSeconds(600), START.plusSeconds(2400),
                START.plusSeconds(2400), 3_700));
        await().atMost(Duration.ofSeconds(30)).until(() -> anomalies(second) == 1);

        assertThat(anomalies(first)).isZero();
        Map<String, Object> row = jdbc.sql("SELECT * FROM anomaly WHERE session_id = :id").param("id", second)
                .query().singleRow();
        assertThat(row.get("rule")).isEqualTo("OVERLAPPING_CARD_USE");
        assertThat(row.get("severity")).isEqualTo("HIGH");
        assertThat(row.get("detail").toString()).contains(first.toString()).contains("CF-503");
    }

    @Test
    void aSessionWithoutChargingEndTimeIsEvaluatedAgainstItsStopTime() throws Exception {
        UUID zeroEnergy = UUID.randomUUID();
        send(session(zeroEnergy, "CF-505", "CARD-505", START, null, START.plusSeconds(3600), 0));

        await().atMost(Duration.ofSeconds(30)).until(() -> anomalies(zeroEnergy) == 1);
        assertThat(jdbc.sql("SELECT rule || '/' || severity FROM anomaly WHERE session_id = :p").param("p", zeroEnergy)
                .query(String.class).single()).isEqualTo("IDLE_ZERO_ENERGY/MEDIUM");
    }

    @Test
    void aNormalSessionIsRememberedButProducesNoAnomaly() throws Exception {
        UUID id = UUID.randomUUID();
        send(session(id, "CF-506", "CARD-506", START, START.plusSeconds(480), START.plusSeconds(900), 3_700));

        awaitSeen(id);
        List<String> rules = jdbc.sql("SELECT rule FROM anomaly WHERE session_id = :p").param("p", id)
                .query(String.class).list();
        assertThat(rules).isEmpty();
    }
}
