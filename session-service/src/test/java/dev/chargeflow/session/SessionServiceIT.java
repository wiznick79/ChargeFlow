package dev.chargeflow.session;

import tools.jackson.databind.JsonNode;
import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.ConnectorStatus;
import dev.chargeflow.common.event.MeterValuesReceived;
import dev.chargeflow.common.event.StationBooted;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.event.StationHeartbeat;
import dev.chargeflow.common.event.StationStatusChanged;
import dev.chargeflow.common.event.TransactionStarted;
import dev.chargeflow.common.event.TransactionStopped;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import io.micrometer.core.instrument.MeterRegistry;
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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Kafka → session-service → Postgres/Redis (+ session.completed, DLT) against real containers. */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@Testcontainers
class SessionServiceIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        // socketTimeout (seconds): a query against an unreachable database fails instead of hanging
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&currentSchema=session&socketTimeout=1");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("chargeflow.session.online-ttl", () -> "5s");
        // Short retry window for non-transient failures, and a database that fails fast when it is
        // unreachable (instead of blocking the consumer), for outageLongerThanRetryWindowDoesNotDeadLetter.
        registry.add("chargeflow.session.retry.max-elapsed", () -> "2s");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "1000");
        registry.add("spring.datasource.hikari.validation-timeout", () -> "500");
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    CardSync cardSync;
    @Autowired
    MeterRegistry meters;
    @Autowired
    MockMvc mvc;

    private static final Instant T0 = Instant.parse("2026-03-01T10:00:00Z");
    private static KafkaProducer<String, String> producer;
    private static TopicProbe completedTopic;
    private static TopicProbe dltTopic;

    @BeforeAll
    static void startClients() {
        producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        completedTopic = new TopicProbe(KAFKA.getBootstrapServers(), Topics.SESSION_COMPLETED);
        dltTopic = new TopicProbe(KAFKA.getBootstrapServers(), Topics.dlt(Topics.STATION_EVENTS));
    }

    @AfterAll
    static void stopClients() {
        producer.close();
        completedTopic.close();
        dltTopic.close();
    }

    // ---- helpers -------------------------------------------------------------------------------

    private static void send(StationEvent event) throws Exception {
        sendRaw(event.stationId(), ChargeFlowJson.mapper().writeValueAsString(event));
    }

    private static void sendRaw(String key, String value) throws Exception {
        producer.send(new ProducerRecord<>(Topics.STATION_EVENTS, key, value)).get();
    }

    private static final int V = StationEvent.CURRENT_VERSION;

    private static StationBooted boot(String station) {
        return new StationBooted(UUID.randomUUID(), station, T0, T0, V, "Acme", "AC22", "1.0");
    }

    private static StationStatusChanged status(String station, int connector, ConnectorStatus status) {
        return new StationStatusChanged(UUID.randomUUID(), station, T0, T0, V, connector, status, "NoError");
    }

    private static TransactionStarted start(String station, long tx, long meter) {
        return new TransactionStarted(UUID.randomUUID(), station, T0, T0, V, tx, 1, "CARD-001", meter);
    }

    private static MeterValuesReceived meter(String station, Long tx, long energy) {
        return new MeterValuesReceived(UUID.randomUUID(), station, T0.plusSeconds(300), T0, V, 1, tx, energy, 7200);
    }

    private static TransactionStopped stop(String station, long tx, long meter) {
        return new TransactionStopped(UUID.randomUUID(), station, T0.plusSeconds(1800), T0, V, tx, "CARD-001", meter, "Local");
    }

    private static StationHeartbeat heartbeat(String station) {
        return new StationHeartbeat(UUID.randomUUID(), station, T0, Instant.now(), V);
    }

    /** Events of one station are consumed in order, so once the sentinel is processed, all earlier ones are. */
    private void awaitProcessed(StationEvent sentinel) {
        await().atMost(Duration.ofSeconds(30)).until(() -> processedCount(sentinel.eventId()) == 1);
    }

    private int processedCount(UUID eventId) {
        return jdbc.sql("SELECT count(*) FROM processed_event WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private Optional<Map<String, Object>> session(String station, long tx) {
        return jdbc.sql("SELECT * FROM charging_session WHERE station_id = :s AND transaction_id = :t")
                .param("s", station).param("t", tx).query().listOfRows().stream().findFirst();
    }

    private List<JsonNode> completedFor(String station) {
        return completedTopic.matching(r -> r.value().contains("\"" + station + "\"")).stream()
                .map(SessionServiceIT::readJson).toList();
    }

    private static JsonNode readJson(ConsumerRecord<String, String> record) {
        try {
            return ChargeFlowJson.mapper().readTree(record.value());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<Object, Object> live(String station) {
        return redis.opsForHash().entries(RedisKeys.station(station));
    }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    void fullSessionIsStoredCompletedPublishedAndReflectedInRedis() throws Exception {
        String st = "CF-201";
        long tx = 2001;
        send(boot(st));
        send(status(st, 0, ConnectorStatus.AVAILABLE));
        send(status(st, 1, ConnectorStatus.AVAILABLE));
        send(start(st, tx, 1000));
        send(meter(st, tx, 1600));
        send(meter(st, tx, 2200));
        var duringCharging = heartbeat(st);
        send(duringCharging);
        awaitProcessed(duringCharging);

        // mid-session: ACTIVE with live energy, and Redis points at the session
        assertThat(session(st, tx)).hasValueSatisfying(row -> {
            assertThat(row.get("status")).isEqualTo("ACTIVE");
            assertThat(row.get("energy_wh")).isEqualTo(1200L);
        });
        assertThat(live(st)).containsEntry("connector.1.session", session(st, tx).orElseThrow().get("id").toString())
                .containsEntry("latestPowerW", "7200").containsEntry("latestEnergyWh", "2200")
                .containsEntry("status", "AVAILABLE").containsEntry("vendor", "Acme");

        var stop = stop(st, tx, 2500);
        send(stop);
        awaitProcessed(stop);

        var row = session(st, tx).orElseThrow();
        assertThat(row.get("status")).isEqualTo("COMPLETED");
        assertThat(row.get("energy_wh")).isEqualTo(1500L);
        assertThat(row.get("meter_start_wh")).isEqualTo(1000L);
        assertThat(row.get("meter_stop_wh")).isEqualTo(2500L);
        assertThat(row.get("id_tag")).isEqualTo("CARD-001");

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(completedFor(st)).hasSize(1));
        JsonNode completed = completedFor(st).get(0);
        assertThat(completed.get("sessionId").asString()).isEqualTo(row.get("id").toString());
        assertThat(completed.get("energyWh").asLong()).isEqualTo(1500);
        assertThat(completed.get("idTag").asString()).isEqualTo("CARD-001");
        assertThat(completed.get("connectorId").asInt()).isEqualTo(1);
        assertThat(completed.get("stoppedAt").asString()).isEqualTo("2026-03-01T10:30:00Z");
        // the stop reading (2500) is above the last meter reading (2200): energy flowed until the stop
        assertThat(completed.get("chargingEndedAt").asString()).isEqualTo("2026-03-01T10:30:00Z");

        assertThat(live(st)).doesNotContainKeys("connector.1.session", "activeSessionId")
                .containsEntry("latestPowerW", "0");
        assertThat(redis.hasKey(RedisKeys.stationOnline(st))).isTrue();
        assertThat(redis.opsForSet().isMember(RedisKeys.STATIONS, st)).isTrue();
    }

    @Test
    void completedSessionReportsWhenChargingEndedSoBillingCanChargeIdleTime() throws Exception {
        String st = "CF-208";
        long tx = 2008;
        send(start(st, tx, 1000));
        send(new MeterValuesReceived(UUID.randomUUID(), st, T0.plusSeconds(300), T0, V, 1, tx, 1800, 7200));
        send(new MeterValuesReceived(UUID.randomUUID(), st, T0.plusSeconds(600), T0, V, 1, tx, 2000, 7200));
        send(new MeterValuesReceived(UUID.randomUUID(), st, T0.plusSeconds(900), T0, V, 1, tx, 2000, 0)); // full
        var stop = stop(st, tx, 2000);                                                                   // 10:30
        send(stop);
        awaitProcessed(stop);

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(completedFor(st)).hasSize(1));
        JsonNode completed = completedFor(st).get(0);
        assertThat(completed.get("chargingEndedAt").asString()).isEqualTo("2026-03-01T10:10:00Z");
        assertThat(completed.get("stoppedAt").asString()).isEqualTo("2026-03-01T10:30:00Z");
        assertThat(completed.get("energyWh").asLong()).isEqualTo(1000);
    }

    @Test
    void redeliveredAndRepeatedEventsDoNotCorruptState() throws Exception {
        String st = "CF-202";
        long tx = 2002;
        var start = start(st, tx, 100);
        send(start);
        send(start);                               // exact redelivery (same eventId)
        send(start(st, tx, 100));                  // same transaction, new eventId
        send(meter(st, tx, 400));
        var stop = stop(st, tx, 900);
        send(stop);
        send(stop);                                // redelivered stop
        send(stop(st, tx, 900));                   // repeated stop, new eventId
        var sentinel = heartbeat(st);
        send(sentinel);
        awaitProcessed(sentinel);

        assertThat(jdbc.sql("SELECT count(*) FROM charging_session WHERE station_id = :s").param("s", st)
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(session(st, tx).orElseThrow()).containsEntry("energy_wh", 800L).containsEntry("status", "COMPLETED");
        assertThat(processedCount(start.eventId())).isEqualTo(1);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(completedFor(st)).hasSize(1));
        assertThat(completedFor(st)).hasSize(1); // still exactly one after everything was processed
    }

    @Test
    void meterValuesBeforeStartAreToleratedAndLaterStartWorks() throws Exception {
        String st = "CF-203";
        long tx = 2003;
        send(meter(st, tx, 500));                  // no such transaction yet
        send(meter(st, null, 500));                // no transaction id at all
        var start = start(st, tx, 400);
        send(start);
        awaitProcessed(start);

        assertThat(session(st, tx)).hasValueSatisfying(row -> {
            assertThat(row.get("status")).isEqualTo("ACTIVE");
            assertThat(row.get("energy_wh")).isEqualTo(0L);
        });
    }

    @Test
    void stopBeforeStartLeavesAnIncompleteSessionThatTheLateStartCompletes() throws Exception {
        String st = "CF-204";
        long tx = 2004;
        var stop = stop(st, tx, 5000);
        send(stop);
        awaitProcessed(stop);

        assertThat(session(st, tx)).hasValueSatisfying(row -> {
            assertThat(row.get("status")).isEqualTo("INCOMPLETE");
            assertThat(row.get("started_at")).isNull();
        });
        assertThat(completedFor(st)).isEmpty();

        var start = start(st, tx, 3000);
        send(start);
        awaitProcessed(start);

        assertThat(session(st, tx).orElseThrow()).containsEntry("status", "COMPLETED").containsEntry("energy_wh", 2000L);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(completedFor(st)).hasSize(1));
        assertThat(completedFor(st).get(0).get("energyWh").asLong()).isEqualTo(2000);
    }

    @Test
    void poisonMessagesGoToTheDeadLetterTopicAndTheConsumerKeepsGoing() throws Exception {
        String st = "CF-205";
        sendRaw(st, "{this is not json");
        sendRaw(st, "{\"type\":\"NoSuchEvent\",\"stationId\":\"" + st + "\"}");
        var after = heartbeat(st);
        send(after);
        awaitProcessed(after);                     // consumer was not blocked by the poison records

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(dltTopic.matching(r -> st.equals(r.key()))).hasSize(2));
        ConsumerRecord<String, String> dead = dltTopic.matching(r -> st.equals(r.key())).get(0);
        assertThat(dead.value()).isEqualTo("{this is not json");
        assertThat(dead.headers().toArray()).extracting(Header::key)
                .contains("kafka_dlt-exception-fqcn", "kafka_dlt-original-topic");
    }

    @Test
    void contradictoryEventIsDeadLetteredAndLeavesTheSessionUntouched() throws Exception {
        String st = "CF-206";
        long tx = 2006;
        var start = start(st, tx, 5000);
        send(start);
        var badStop = stop(st, tx, 4000);          // meter went backwards
        send(badStop);
        var after = heartbeat(st);
        send(after);
        awaitProcessed(after);

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(dltTopic.matching(r -> r.value().contains(badStop.eventId().toString()))).hasSize(1));
        assertThat(session(st, tx).orElseThrow()).containsEntry("status", "ACTIVE");
        assertThat(processedCount(badStop.eventId())).isZero(); // rolled back, not marked as processed
        assertThat(completedFor(st)).isEmpty();
    }

    @Test
    void onlineFlagExpiresWhenTheStationGoesQuiet() throws Exception {
        String st = "CF-207";
        var beat = heartbeat(st);
        send(beat);
        awaitProcessed(beat);

        assertThat(redis.hasKey(RedisKeys.stationOnline(st))).isTrue();
        assertThat(live(st)).containsKey("lastHeartbeat");
        assertThat(redis.getExpire(RedisKeys.stationOnline(st))).isBetween(1L, 5L);

        await().atMost(Duration.ofSeconds(15)).until(() -> !redis.hasKey(RedisKeys.stationOnline(st)));
        assertThat(live(st)).containsKey("lastHeartbeat"); // the last known state outlives the flag
    }

    @Test
    void acceptedCardsAreSyncedFromPostgresToRedis() {
        jdbc.sql("INSERT INTO auth_card (id_tag, status) VALUES ('IT-OK', 'ACCEPTED'), ('IT-BLOCKED', 'BLOCKED')"
                + " ON CONFLICT (id_tag) DO NOTHING").update();

        cardSync.run(new DefaultApplicationArguments());

        assertThat(redis.opsForSet().isMember(RedisKeys.CARDS, "IT-OK")).isTrue();
        assertThat(redis.opsForSet().isMember(RedisKeys.CARDS, "IT-BLOCKED")).isFalse();
    }

    @Test
    void latencyIsRecordedOnceForNewEventsAndNotForDuplicates() throws Exception {
        String st = "CF-230";
        long before = meters.get("chargeflow.session.event.latency").timer().count();
        var hb = heartbeat(st);
        send(hb);
        awaitProcessed(hb);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meters.get("chargeflow.session.event.latency").timer().count()).isEqualTo(before + 1));

        send(hb);                                  // same event id again: duplicate, not measured
        var sentinel = status(st, 0, ConnectorStatus.AVAILABLE);
        send(sentinel);
        awaitProcessed(sentinel);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meters.get("chargeflow.session.event.latency").timer().count()).isEqualTo(before + 2));
    }

    @Test
    void outageLongerThanRetryWindowDoesNotDeadLetter() throws Exception {
        String st = "CF-209";
        long tx = 2009;
        var start = start(st, tx, 100);

        var docker = POSTGRES.getDockerClient();
        docker.pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            send(start);
            // Well past the 2 s window: a bounded policy has given up by now (0.5 + 1 + 2 s of back-off
            // plus ~1 s per failed attempt), so only an outage-aware policy still has the record.
            Thread.sleep(10_000);
        } finally {
            docker.unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }

        await().atMost(Duration.ofSeconds(60)).until(() -> session(st, tx).isPresent());
        assertThat(session(st, tx).orElseThrow()).containsEntry("status", "ACTIVE");
        assertThat(dltTopic.matching(r -> r.value().contains(start.eventId().toString()))).isEmpty();
    }

    @Test
    void prometheusEndpointExposesLatencyBuckets() throws Exception {
        String body = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/actuator/prometheus"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("chargeflow_session_event_latency_seconds_bucket")
                .contains("chargeflow_session_event_latency_seconds_bucket{application=\"session-service\",le=\"2.0\"}");
    }
}
