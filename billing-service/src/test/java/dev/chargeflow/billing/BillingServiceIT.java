package dev.chargeflow.billing;

import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import tools.jackson.databind.JsonNode;
import dev.chargeflow.billing.messaging.KafkaOutboxPublisher;
import dev.chargeflow.billing.messaging.OutboxPublisher;
import dev.chargeflow.billing.persistence.CdrRepository;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.SessionCompleted;
import dev.chargeflow.common.json.ChargeFlowJson;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** session.completed → billing-service → CDR in Postgres → outbox → billing.cdr-created, on real containers. */
// @Testcontainers is declared first so its containers are stopped after Spring has closed the
// context (callbacks after the tests run in reverse order). Otherwise the outbox poller keeps
// hitting a stopped database and delays JVM exit. @DirtiesContext closes the context right away.
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(BillingServiceIT.FlakyPublisherConfig.class)
class BillingServiceIT {

    /** The real Kafka publisher, but able to fail on demand to prove the outbox retries. */
    static final class FlakyPublisher implements OutboxPublisher {
        final AtomicBoolean failing = new AtomicBoolean();
        final AtomicInteger failures = new AtomicInteger();
        private final OutboxPublisher delegate;

        FlakyPublisher(OutboxPublisher delegate) {
            this.delegate = delegate;
        }

        @Override
        public void publish(String topic, String key, String payload) {
            if (failing.get()) {
                failures.incrementAndGet();
                throw new IllegalStateException("simulated broker outage");
            }
            delegate.publish(topic, key, payload);
        }
    }

    @Test
    void prometheusEndpointIsExposed() throws Exception {
        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("jvm_memory_used_bytes")));
    }

    @TestConfiguration
    static class FlakyPublisherConfig {
        @Bean
        @Primary
        FlakyPublisher flakyPublisher(KafkaTemplate<String, String> kafka) {
            return new FlakyPublisher(new KafkaOutboxPublisher(kafka, Duration.ofSeconds(5)));
        }
    }

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        // socketTimeout (seconds): a query against an unreachable database fails instead of hanging
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&currentSchema=billing&socketTimeout=1");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("chargeflow.billing.outbox.poll-interval", () -> "200ms");
        // Short retry window for non-transient failures, and a database that fails fast when it is
        // unreachable (instead of blocking the consumer), for outageLongerThanRetryWindowDoesNotDeadLetter.
        registry.add("chargeflow.billing.retry.max-elapsed", () -> "2s");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "1000");
        registry.add("spring.datasource.hikari.validation-timeout", () -> "500");
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    MockMvc mvc;
    @Autowired
    CdrRepository cdrs;
    @Autowired
    MeterRegistry meters;
    @Autowired
    FlakyPublisher publisher;

    // Sessions in these tests start in 2024, when only tariff v1 (valid from 2020) exists.
    private static final Instant START = Instant.parse("2024-03-01T10:00:00Z");
    private static KafkaProducer<String, String> producer;
    private static TopicProbe cdrCreated;
    private static TopicProbe dlt;

    @BeforeAll
    static void startClients() {
        producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        cdrCreated = new TopicProbe(KAFKA.getBootstrapServers(), Topics.CDR_CREATED);
        dlt = new TopicProbe(KAFKA.getBootstrapServers(), Topics.dlt(Topics.SESSION_COMPLETED));
    }

    @AfterAll
    static void stopClients() {
        producer.close();
        cdrCreated.close();
        dlt.close();
    }

    @BeforeEach
    void baseTariff() {
        publisher.failing.set(false);
        jdbc.sql("""
                INSERT INTO tariff (version, price_per_kwh, start_fee, idle_fee_per_min, currency, valid_from)
                VALUES (1, 0.4000, 1.00, 0.1000, 'EUR', '2020-01-01T00:00:00Z')
                ON CONFLICT (version) DO NOTHING""").update();
    }

    // ---- helpers -------------------------------------------------------------------------------

    private static SessionCompleted session(UUID sessionId, String station, Instant started, Instant chargingEnded,
                                            Instant stopped, long energyWh) {
        return new SessionCompleted(UUID.randomUUID(), sessionId, station, 1, "CARD-001", started, stopped,
                chargingEnded, energyWh, SessionCompleted.CURRENT_VERSION);
    }

    private static void send(SessionCompleted event) throws Exception {
        sendRaw(event.sessionId().toString(), ChargeFlowJson.mapper().writeValueAsString(event));
    }

    private static void sendRaw(String key, String value) throws Exception {
        producer.send(new ProducerRecord<>(Topics.SESSION_COMPLETED, key, value)).get();
    }

    private Map<String, Object> cdr(UUID sessionId) {
        return jdbc.sql("SELECT * FROM charge_detail_record WHERE session_id = :id").param("id", sessionId)
                .query().listOfRows().stream().findFirst().orElse(null);
    }

    private void awaitCdr(UUID sessionId) {
        await().atMost(Duration.ofSeconds(30)).until(() -> cdr(sessionId) != null);
    }

    private int count(String sql, Object param) {
        return jdbc.sql(sql).param("p", param).query(Integer.class).single();
    }

    private List<ConsumerRecord<String, String>> announced(UUID sessionId) {
        return cdrCreated.matching(r -> sessionId.toString().equals(r.key()));
    }

    private static BigDecimal bd(String v) {
        return new BigDecimal(v);
    }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    void completedSessionIsPricedStoredAndAnnouncedThroughTheOutbox() throws Exception {
        UUID id = UUID.randomUUID();
        // 12.345 kWh, then 25 min 30 s plugged in without charging
        send(session(id, "CF-301", START, START.plusSeconds(1800), START.plusSeconds(1800 + 25 * 60 + 30), 12_345));
        awaitCdr(id);

        Map<String, Object> row = cdr(id);
        assertThat((BigDecimal) row.get("energy_amount")).isEqualTo(bd("4.94"));      // 12.345 × 0.40 = 4.938
        assertThat((BigDecimal) row.get("start_fee")).isEqualTo(bd("1.00"));
        assertThat((BigDecimal) row.get("idle_fee")).isEqualTo(bd("2.50"));            // 25 full minutes × 0.10
        assertThat((BigDecimal) row.get("amount")).isEqualTo(bd("8.44"));
        assertThat(((BigDecimal) row.get("amount")).scale()).isEqualTo(2);
        assertThat(row.get("idle_minutes")).isEqualTo(25);
        assertThat(row.get("currency").toString().trim()).isEqualTo("EUR");
        assertThat(row.get("tariff_version")).isEqualTo(1);
        assertThat(row.get("energy_wh")).isEqualTo(12_345L);
        assertThat(row.get("station_id")).isEqualTo("CF-301");

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(announced(id)).hasSize(1));
        JsonNode event = ChargeFlowJson.mapper().readTree(announced(id).get(0).value());
        assertThat(event.get("id").asString()).isEqualTo(row.get("id").toString());
        assertThat(event.get("sessionId").asString()).isEqualTo(id.toString());
        assertThat(event.get("amount").decimalValue()).isEqualByComparingTo("8.44");
        assertThat(event.get("currency").asString()).isEqualTo("EUR");
        assertThat(event.get("tariffVersion").asInt()).isEqualTo(1);
        assertThat(event.get("energyWh").asLong()).isEqualTo(12_345);
        assertThat(count("SELECT count(*) FROM outbox WHERE msg_key = :p AND published_at IS NOT NULL", id.toString()))
                .isEqualTo(1);
    }

    @Test
    void replayedSessionIsBilledExactlyOnce() throws Exception {
        UUID id = UUID.randomUUID();
        double duplicatesBefore = meters.counter("chargeflow.billing.sessions", "outcome", "duplicate").count();
        var original = session(id, "CF-302", START, START.plusSeconds(600), START.plusSeconds(600), 5_000);

        send(original);
        send(original);                                                                 // exact redelivery
        send(session(id, "CF-302", START, START.plusSeconds(600), START.plusSeconds(600), 5_000)); // new eventId
        awaitCdr(id);
        await().atMost(Duration.ofSeconds(30)).until(() ->
                meters.counter("chargeflow.billing.sessions", "outcome", "duplicate").count() >= duplicatesBefore + 2);

        assertThat(count("SELECT count(*) FROM charge_detail_record WHERE session_id = :p", id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox WHERE msg_key = :p", id.toString())).isEqualTo(1);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(announced(id)).hasSize(1));
        assertThat(announced(id)).hasSize(1);
        assertThat((BigDecimal) cdr(id).get("amount")).isEqualTo(bd("3.00")); // 5 kWh × 0.40 + 1.00 start fee
    }

    @Test
    void theDatabaseItselfRefusesASecondCdrForTheSameSession() throws Exception {
        UUID id = UUID.randomUUID();
        send(session(id, "CF-303", START, START, START, 1_000));
        awaitCdr(id);

        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO charge_detail_record (id, session_id, station_id, started_at, stopped_at, energy_wh,
                    idle_minutes, energy_amount, start_fee, idle_fee, amount, currency, tariff_version)
                VALUES (:id, :session, 'CF-303', now(), now(), 1, 0, 0, 0, 0, 0, 'EUR', 1)""")
                .param("id", UUID.randomUUID()).param("session", id).update())
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void theTariffInForceWhenTheSessionStartedIsUsedAndItsVersionIsStored() throws Exception {
        jdbc.sql("""
                INSERT INTO tariff (version, price_per_kwh, start_fee, idle_fee_per_min, currency, valid_from) VALUES
                (2, 0.5000, 0.00, 0.2000, 'EUR', '2025-06-01T00:00:00Z'),
                (3, 0.6000, 0.25, 0.0000, 'EUR', '2026-01-01T00:00:00Z')
                ON CONFLICT (version) DO NOTHING""").update();
        UUID v1 = UUID.randomUUID();
        UUID v2 = UUID.randomUUID();
        UUID v3 = UUID.randomUUID();
        Instant t1 = Instant.parse("2025-03-01T10:00:00Z");
        Instant t2 = Instant.parse("2025-07-01T10:00:00Z");
        Instant t3 = Instant.parse("2026-02-01T10:00:00Z");

        send(session(v1, "CF-304", t1, t1, t1, 10_000));
        send(session(v2, "CF-304", t2, t2, t2, 10_000));
        send(session(v3, "CF-304", t3, t3, t3, 10_000));
        awaitCdr(v1);
        awaitCdr(v2);
        awaitCdr(v3);

        assertThat(cdr(v1)).containsEntry("tariff_version", 1);
        assertThat((BigDecimal) cdr(v1).get("amount")).isEqualTo(bd("5.00"));   // 10 × 0.40 + 1.00
        assertThat(cdr(v2)).containsEntry("tariff_version", 2);
        assertThat((BigDecimal) cdr(v2).get("amount")).isEqualTo(bd("5.00"));   // 10 × 0.50 + 0.00
        assertThat(cdr(v3)).containsEntry("tariff_version", 3);
        assertThat((BigDecimal) cdr(v3).get("amount")).isEqualTo(bd("6.25"));   // 10 × 0.60 + 0.25
    }

    @Test
    void sessionWithoutEnergyIsFreeButStillRecorded() throws Exception {
        UUID id = UUID.randomUUID();
        send(session(id, "CF-305", START, START, START.plusSeconds(3600), 0));
        awaitCdr(id);

        assertThat((BigDecimal) cdr(id).get("amount")).isEqualTo(bd("0.00"));
        assertThat(cdr(id)).containsEntry("idle_minutes", 0);
    }

    @Test
    void sessionWithoutChargingEndTimeHasNoIdleFee() throws Exception {
        UUID id = UUID.randomUUID();
        send(session(id, "CF-306", START, null, START.plusSeconds(3600), 1_000));
        awaitCdr(id);

        assertThat(cdr(id)).containsEntry("idle_minutes", 0);
        assertThat((BigDecimal) cdr(id).get("amount")).isEqualTo(bd("1.40")); // 0.40 + 1.00
    }

    @Test
    void sessionStartedBeforeAnyTariffExistedIsDeadLetteredAndTheConsumerContinues() throws Exception {
        UUID unpriceable = UUID.randomUUID();
        UUID fine = UUID.randomUUID();
        Instant ancient = Instant.parse("2010-01-01T00:00:00Z");
        send(session(unpriceable, "CF-307", ancient, ancient, ancient, 1_000));
        send(session(fine, "CF-307", START, START, START, 1_000));
        awaitCdr(fine);

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(dlt.matching(r -> unpriceable.toString().equals(r.key()))).hasSize(1));
        assertThat(cdr(unpriceable)).isNull();
        Header reason = dlt.matching(r -> unpriceable.toString().equals(r.key())).get(0)
                .headers().lastHeader("kafka_dlt-exception-message");
        assertThat(new String(reason.value())).contains("No tariff valid at");
    }

    @Test
    void unparsableAndContradictoryRecordsAreDeadLettered() throws Exception {
        UUID backwards = UUID.randomUUID();
        sendRaw("garbage-key", "{definitely not json");
        send(session(backwards, "CF-308", START, START, START.minusSeconds(60), 1_000)); // stopped before start

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(dlt.matching(r -> "garbage-key".equals(r.key()))).hasSize(1);
            assertThat(dlt.matching(r -> backwards.toString().equals(r.key()))).hasSize(1);
        });
        assertThat(cdr(backwards)).isNull();
    }

    @Test
    void anOutboxRowSurvivesABrokerOutageAndIsPublishedWhenItRecovers() throws Exception {
        UUID id = UUID.randomUUID();
        publisher.failing.set(true);
        int failuresBefore = publisher.failures.get();

        send(session(id, "CF-309", START, START, START, 2_000));
        awaitCdr(id);
        await().atMost(Duration.ofSeconds(20)).until(() -> publisher.failures.get() >= failuresBefore + 2);

        // billed, but the announcement is still waiting in the outbox
        assertThat(count("SELECT count(*) FROM outbox WHERE msg_key = :p AND published_at IS NULL", id.toString()))
                .isEqualTo(1);
        assertThat(announced(id)).isEmpty();

        publisher.failing.set(false);

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(announced(id)).hasSize(1));
        assertThat(count("SELECT count(*) FROM outbox WHERE msg_key = :p AND published_at IS NOT NULL", id.toString()))
                .isEqualTo(1);
    }

    @Test
    void outageLongerThanRetryWindowDoesNotDeadLetter() throws Exception {
        UUID id = UUID.randomUUID();

        var docker = POSTGRES.getDockerClient();
        docker.pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            send(session(id, "CF-311", START, START, START.plusSeconds(600), 3_000));
            // Well past the 2 s window: a bounded policy has given up by now (0.5 + 1 + 2 s of back-off
            // plus ~1 s per failed attempt), so only an outage-aware policy still has the record.
            Thread.sleep(10_000);
        } finally {
            docker.unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }

        await().atMost(Duration.ofSeconds(60)).until(() -> cdr(id) != null);
        assertThat(count("SELECT count(*) FROM charge_detail_record WHERE session_id = :p", id)).isEqualTo(1);
        assertThat(dlt.matching(r -> id.toString().equals(r.key()))).isEmpty();
    }

    @Test
    void cdrRepositoryReportsAReplayAsNotInserted() throws Exception {
        UUID id = UUID.randomUUID();
        send(session(id, "CF-310", START, START, START, 1_000));
        awaitCdr(id);

        var again = new CdrRepository.CdrRow(UUID.randomUUID(), id, "CF-310", "CARD-001", START, START, 1_000,
                dev.chargeflow.billing.domain.Pricer.price(
                        new dev.chargeflow.billing.domain.Tariff(1, bd("0.40"), bd("1.00"), bd("0.10"), "EUR", START),
                        1_000, 0),
                "EUR", 1, Instant.now());

        assertThat(cdrs.insertIfAbsent(again)).isFalse();
    }
}
