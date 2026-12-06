package dev.chargeflow.session.cards;

import tools.jackson.databind.JsonNode;
import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.ChargeDetailRecord;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.event.TransactionStarted;
import dev.chargeflow.common.event.TransactionStopped;
import dev.chargeflow.common.json.ChargeFlowJson;
import dev.chargeflow.session.CardSync;
import dev.chargeflow.session.TopicProbe;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** billing.cdr-created → monthly card spend → card status and the Redis card set, on real containers. */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@Testcontainers
class CdrSpendIT {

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
        // a CDR whose session is unknown is retried this long, then dead-lettered
        registry.add("chargeflow.session.retry.max-elapsed", () -> "2s");
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    CardLimits limits;
    @Autowired
    CardSync cardSync;

    private static final int V = StationEvent.CURRENT_VERSION;
    private static KafkaProducer<String, String> producer;
    private static TopicProbe cdrDlt;

    @BeforeAll
    static void startClients() {
        producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        cdrDlt = new TopicProbe(KAFKA.getBootstrapServers(), Topics.dlt(Topics.CDR_CREATED));
    }

    @AfterAll
    static void stopClients() {
        producer.close();
        cdrDlt.close();
    }

    // ---- helpers -------------------------------------------------------------------------------

    private void putCard(String idTag, String json) throws Exception {
        mvc.perform(put("/admin/cards/" + idTag).contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isOk());
    }

    private UUID createFleet(String name, String limit) throws Exception {
        String body = mvc.perform(post("/admin/fleets").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"monthlyLimit\":" + limit + ",\"currency\":\"EUR\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(ChargeFlowJson.mapper().readTree(body).get("id").asString());
    }

    private static void send(String topic, String key, Object value) throws Exception {
        producer.send(new ProducerRecord<>(topic, key, ChargeFlowJson.mapper().writeValueAsString(value))).get();
    }

    /** Runs a session through the station-event pipeline and returns its id once it is COMPLETED. */
    private UUID completedSession(String station, long tx, String idTag) throws Exception {
        Instant t0 = Instant.now().minusSeconds(3600);
        send(Topics.STATION_EVENTS, station,
                new TransactionStarted(UUID.randomUUID(), station, t0, t0, V, tx, 1, idTag, 1000));
        send(Topics.STATION_EVENTS, station,
                new TransactionStopped(UUID.randomUUID(), station, t0.plusSeconds(1800), t0, V, tx, idTag, 9000, "Local"));
        await().atMost(Duration.ofSeconds(30)).until(() -> "COMPLETED".equals(jdbc.sql(
                        "SELECT status FROM charging_session WHERE station_id = :s AND transaction_id = :t")
                .param("s", station).param("t", tx).query(String.class).optional().orElse(null)));
        return jdbc.sql("SELECT id FROM charging_session WHERE station_id = :s AND transaction_id = :t")
                .param("s", station).param("t", tx).query(UUID.class).single();
    }

    /** Inserts a COMPLETED session directly (for the tests that call the service without Kafka). */
    private UUID insertedSession(String station, long tx, String idTag) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO charging_session (id, station_id, transaction_id, connector_id, id_tag, status,
                    started_at, stopped_at, meter_start_wh, meter_stop_wh, energy_wh)
                VALUES (:id, :s, :t, 1, :tag, 'COMPLETED', now() - interval '1 hour', now(), 0, 1000, 1000)
                """).param("id", id).param("s", station).param("t", tx).param("tag", idTag).update();
        return id;
    }

    private static ChargeDetailRecord cdr(UUID sessionId, String amount, String currency) {
        return new ChargeDetailRecord(UUID.randomUUID(), sessionId, "CF-X", 1000, new BigDecimal(amount), currency, 1,
                Instant.now(), ChargeDetailRecord.CURRENT_VERSION);
    }

    private static void publish(ChargeDetailRecord cdr) throws Exception {
        send(Topics.CDR_CREATED, cdr.sessionId().toString(), cdr);
    }

    private void awaitApplied(ChargeDetailRecord cdr) {
        await().atMost(Duration.ofSeconds(30)).until(() -> applied(cdr.id()));
    }

    private boolean applied(UUID cdrId) {
        return jdbc.sql("SELECT count(*) FROM cdr_applied WHERE cdr_id = :id").param("id", cdrId)
                .query(Integer.class).single() == 1;
    }

    private String cardStatus(String idTag) {
        return jdbc.sql("SELECT status FROM auth_card WHERE id_tag = :t").param("t", idTag).query(String.class).single();
    }

    private BigDecimal spend(String idTag) {
        return jdbc.sql("SELECT coalesce(sum(amount), 0) FROM card_spend WHERE id_tag = :t AND currency = 'EUR'")
                .param("t", idTag).query(BigDecimal.class).single();
    }

    private boolean inRedis(String idTag) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(RedisKeys.CARDS, idTag));
    }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    void cdrOverTheCardLimitBlocksTheCardAndAReplayCountsOnce() throws Exception {
        putCard("CARD-LIM", "{\"status\":\"ACCEPTED\",\"ownerName\":\"Lina\",\"monthlyLimit\":1.00,\"currency\":\"EUR\"}");
        assertThat(inRedis("CARD-LIM")).isTrue();
        UUID session = completedSession("CF-501", 5001, "CARD-LIM");

        var cdr = cdr(session, "2.00", "EUR");
        publish(cdr);
        awaitApplied(cdr);

        assertThat(cardStatus("CARD-LIM")).isEqualTo("LIMIT_REACHED");
        assertThat(spend("CARD-LIM")).isEqualByComparingTo("2.00");
        await().atMost(Duration.ofSeconds(5)).until(() -> !inRedis("CARD-LIM"));

        // the same CDR again, then a sentinel on the same key (same partition, so it is consumed after)
        publish(cdr);
        var sentinel = cdr(session, "0.00", "EUR");
        publish(sentinel);
        awaitApplied(sentinel);

        assertThat(spend("CARD-LIM")).isEqualByComparingTo("2.00");
        assertThat(cardStatus("CARD-LIM")).isEqualTo("LIMIT_REACHED");
    }

    @Test
    void aFleetLimitIsSharedByTheCardsOfTheFleet() throws Exception {
        UUID fleet = createFleet("Shared Fleet", "3.00");
        putCard("FLEET-A", "{\"status\":\"ACCEPTED\",\"fleetId\":\"" + fleet + "\"}");
        putCard("FLEET-B", "{\"status\":\"ACCEPTED\",\"fleetId\":\"" + fleet + "\"}");

        var first = cdr(completedSession("CF-511", 5011, "FLEET-A"), "2.00", "EUR");
        publish(first);
        awaitApplied(first);
        assertThat(cardStatus("FLEET-A")).isEqualTo("ACCEPTED");
        assertThat(cardStatus("FLEET-B")).isEqualTo("ACCEPTED");

        var second = cdr(completedSession("CF-512", 5012, "FLEET-B"), "2.00", "EUR");
        publish(second);
        awaitApplied(second);

        assertThat(cardStatus("FLEET-A")).isEqualTo("LIMIT_REACHED");
        assertThat(cardStatus("FLEET-B")).isEqualTo("LIMIT_REACHED");
        await().atMost(Duration.ofSeconds(5)).until(() -> !inRedis("FLEET-A") && !inRedis("FLEET-B"));
    }

    @Test
    void concurrentCdrsOfTwoCardsOfOneFleetBlockBoth() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 5; round++) {
                UUID fleet = createFleet("Concurrent Fleet " + round, "3.00");
                String a = "CONC-" + round + "-A";
                String b = "CONC-" + round + "-B";
                putCard(a, "{\"status\":\"ACCEPTED\",\"fleetId\":\"" + fleet + "\"}");
                putCard(b, "{\"status\":\"ACCEPTED\",\"fleetId\":\"" + fleet + "\"}");
                var cdrA = cdr(insertedSession("CF-52" + round, 1, a), "2.00", "EUR");
                var cdrB = cdr(insertedSession("CF-52" + round, 2, b), "2.00", "EUR");

                CountDownLatch go = new CountDownLatch(1);
                List<Future<?>> done = new ArrayList<>();
                for (var cdr : List.of(cdrA, cdrB)) {
                    done.add(pool.submit(() -> {
                        go.await();
                        return limits.applyCdr(cdr);
                    }));
                }
                go.countDown();
                for (Future<?> f : done) {
                    f.get(20, TimeUnit.SECONDS);
                }

                assertThat(cardStatus(a)).as("round %d card A", round).isEqualTo("LIMIT_REACHED");
                assertThat(cardStatus(b)).as("round %d card B", round).isEqualTo("LIMIT_REACHED");
                assertThat(inRedis(a)).isFalse();
                assertThat(inRedis(b)).isFalse();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void raisingTheLimitThroughPutReAddsTheCardToRedis() throws Exception {
        putCard("CARD-RAISE", "{\"status\":\"ACCEPTED\",\"monthlyLimit\":1.00,\"currency\":\"EUR\"}");
        var cdr = cdr(completedSession("CF-531", 5031, "CARD-RAISE"), "2.00", "EUR");
        publish(cdr);
        awaitApplied(cdr);
        assertThat(cardStatus("CARD-RAISE")).isEqualTo("LIMIT_REACHED");
        await().atMost(Duration.ofSeconds(5)).until(() -> !inRedis("CARD-RAISE"));

        putCard("CARD-RAISE", "{\"status\":\"ACCEPTED\",\"monthlyLimit\":5.00,\"currency\":\"EUR\"}");

        assertThat(cardStatus("CARD-RAISE")).isEqualTo("ACCEPTED");
        assertThat(inRedis("CARD-RAISE")).isTrue();
    }

    @Test
    void aCdrInAnotherCurrencyDoesNotCountTowardTheLimit() throws Exception {
        putCard("CARD-USD", "{\"status\":\"ACCEPTED\",\"monthlyLimit\":1.00,\"currency\":\"EUR\"}");
        var cdr = cdr(insertedSession("CF-541", 1, "CARD-USD"), "5.00", "USD");

        assertThat(limits.applyCdr(cdr)).isEqualTo(CardLimits.Outcome.APPLIED);

        assertThat(cardStatus("CARD-USD")).isEqualTo("ACCEPTED");
        assertThat(inRedis("CARD-USD")).isTrue();
    }

    @Test
    void aBlockedCardStaysBlockedAndAPutThatBlocksRemovesItFromRedis() throws Exception {
        putCard("CARD-BLK", "{\"status\":\"ACCEPTED\"}");
        assertThat(inRedis("CARD-BLK")).isTrue();
        putCard("CARD-BLK", "{\"status\":\"BLOCKED\"}");
        assertThat(inRedis("CARD-BLK")).isFalse();

        limits.applyCdr(cdr(insertedSession("CF-551", 1, "CARD-BLK"), "0.50", "EUR"));

        assertThat(cardStatus("CARD-BLK")).isEqualTo("BLOCKED");
    }

    @Test
    void aSessionWithoutCardIsSkippedAndNotMarkedApplied() {
        var cdr = cdr(insertedSession("CF-561", 1, null), "1.00", "EUR");

        assertThat(limits.applyCdr(cdr)).isEqualTo(CardLimits.Outcome.SKIPPED);
        assertThat(applied(cdr.id())).isFalse();
    }

    @Test
    void aCdrForAnUnknownSessionIsRetriedBrieflyThenDeadLettered() throws Exception {
        var cdr = cdr(UUID.randomUUID(), "1.00", "EUR");
        publish(cdr);

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(cdrDlt.matching(r -> r.value().contains(cdr.id().toString()))).hasSize(1));
        assertThat(applied(cdr.id())).isFalse();
    }

    @Test
    void cardSyncPublishesOnlyEligibleCards() throws Exception {
        putCard("SYNC-OK", "{\"status\":\"ACCEPTED\"}");
        putCard("SYNC-LIM", "{\"status\":\"ACCEPTED\",\"monthlyLimit\":0.00,\"currency\":\"EUR\"}");
        assertThat(cardStatus("SYNC-LIM")).isEqualTo("LIMIT_REACHED");
        redis.opsForSet().add(RedisKeys.CARDS, "SYNC-LIM"); // drift

        cardSync.run(new DefaultApplicationArguments());

        assertThat(inRedis("SYNC-OK")).isTrue();
        assertThat(inRedis("SYNC-LIM")).isFalse();
    }

    @Test
    void getListsTheCards() throws Exception {
        putCard("LIST-1", "{\"status\":\"ACCEPTED\",\"ownerName\":\"Ann\",\"monthlyLimit\":12.50,\"currency\":\"EUR\"}");

        String body = mvc.perform(get("/admin/cards")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode card = null;
        for (JsonNode node : ChargeFlowJson.mapper().readTree(body)) {
            if ("LIST-1".equals(node.get("idTag").asString())) {
                card = node;
            }
        }
        assertThat(card).isNotNull();
        assertThat(card.get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(card.get("ownerName").asString()).isEqualTo("Ann");
        assertThat(card.get("monthlyLimit").decimalValue()).isEqualByComparingTo("12.50");
        assertThat(card.get("currency").asString()).isEqualTo("EUR");
    }

    @Test
    void invalidRequestsAreRejectedAsProblemJson() throws Exception {
        mvc.perform(put("/admin/cards/CARD-NEG").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\",\"monthlyLimit\":-1.00,\"currency\":\"EUR\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(post("/admin/fleets").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Negative\",\"monthlyLimit\":-5,\"currency\":\"EUR\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(put("/admin/cards/CARD-LR").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"LIMIT_REACHED\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/admin/cards/CARD-NOCUR").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\",\"monthlyLimit\":5.00}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/admin/cards/CARD-NOFLEET").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\",\"fleetId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/admin/cards/CARD-SCALE").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\",\"monthlyLimit\":1.005,\"currency\":\"EUR\"}"))
                .andExpect(status().isBadRequest());
        createFleet("Duplicate Fleet", "1.00");
        mvc.perform(post("/admin/fleets").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Duplicate Fleet\",\"monthlyLimit\":1.00,\"currency\":\"EUR\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
    }
}
