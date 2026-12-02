package dev.chargeflow.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.MeterValuesReceived;
import dev.chargeflow.common.event.StationEvent;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The whole system, for real: the executable jars of the gateway, session service, billing service
 * and API plus the simulator run as separate processes against Kafka, Postgres and Redis containers.
 *
 * <p>The simulator runs a fixed number of sessions. The test then recomputes, independently, what
 * every session should have delivered and cost, from the raw {@code ocpp.station-events} stream (the
 * gateway's output), and compares that with what ended up in Postgres, on {@code billing.cdr-created}
 * and in the API. N sessions in, N correct CDRs out, nothing dead-lettered.
 */
@Testcontainers
class PipelineE2EIT {

    private static final int STATIONS = 3;
    private static final int SESSIONS_PER_STATION = 2;
    private static final int EXPECTED_SESSIONS = STATIONS * SESSIONS_PER_STATION;

    // The tariff the test installs, and that the expected amounts are computed from.
    private static final BigDecimal PRICE_PER_KWH = new BigDecimal("0.3900");
    private static final BigDecimal START_FEE = new BigDecimal("0.50");
    private static final BigDecimal IDLE_FEE_PER_MIN = new BigDecimal("0.1000");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("chargeflow").withUsername("chargeflow").withPassword("chargeflow");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static final List<ServiceProcess> STARTED = new ArrayList<>();
    private static ServiceProcess api;
    private static JdbcTemplate db;

    @BeforeAll
    static void startThePipeline() {
        Path logs = Path.of("target", "e2e-logs");
        String jdbc = "jdbc:postgresql://%s:%d/chargeflow".formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432));
        List<String> kafka = List.of("--spring.kafka.bootstrap-servers=" + KAFKA.getBootstrapServers());
        List<String> redis = List.of("--spring.data.redis.host=" + REDIS.getHost(),
                "--spring.data.redis.port=" + REDIS.getMappedPort(6379));
        List<String> dbAuth = List.of("--spring.datasource.username=chargeflow",
                "--spring.datasource.password=chargeflow");

        ServiceProcess gateway = launch("ocpp-gateway", logs, kafka, redis);
        ServiceProcess session = launch("session-service", logs, kafka, redis, dbAuth,
                List.of("--spring.datasource.url=" + jdbc + "?currentSchema=session"));
        ServiceProcess billing = launch("billing-service", logs, kafka, dbAuth,
                List.of("--spring.datasource.url=" + jdbc + "?currentSchema=billing"));
        api = launch("api-dashboard", logs, redis, dbAuth,
                List.of("--spring.datasource.url=" + jdbc + "?readOnlyMode=always"));

        for (ServiceProcess service : STARTED) {
            await().alias(service.name() + " is healthy").atMost(Duration.ofSeconds(120))
                    .pollInterval(Duration.ofSeconds(1)).until(service::isHealthy);
        }

        // Data an operator would provide: a tariff (billing's tables exist now) and the known cards.
        db = new JdbcTemplate(new DriverManagerDataSource(jdbc, "chargeflow", "chargeflow"));
        db.update("""
                INSERT INTO billing.tariff (version, price_per_kwh, start_fee, idle_fee_per_min, currency, valid_from)
                VALUES (1, ?, ?, ?, 'EUR', '2026-01-01T00:00:00Z')""", PRICE_PER_KWH, START_FEE, IDLE_FEE_PER_MIN);
        execRedis("sadd", "chargeflow:cards", "CARD-001", "CARD-002", "CARD-003");

        // The gateway refuses StartTransaction until session-service has seeded the id counter.
        await().alias("transaction id counter is seeded").atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(500)).until(PipelineE2EIT::transactionCounterExists);

        ServiceProcess simulator = launch("station-simulator", logs, List.of(
                "--chargeflow.simulator.gateway-url=ws://localhost:" + gateway.port() + "/ocpp",
                "--chargeflow.simulator.stations=" + STATIONS,
                "--chargeflow.simulator.sessions-per-station=" + SESSIONS_PER_STATION,
                "--chargeflow.simulator.message-interval=1s",
                "--chargeflow.simulator.meter-values-per-session=5",
                "--chargeflow.simulator.idle-between-sessions=1s",
                "--chargeflow.simulator.max-idle-minutes=10",
                "--chargeflow.simulator.seed=7"));
        assertThat(simulator.isAlive()).isTrue();
        assertThat(session.isAlive() && billing.isAlive()).isTrue();
    }

    @AfterAll
    static void stopThePipeline() {
        for (int i = STARTED.size() - 1; i >= 0; i--) {
            STARTED.get(i).close();
        }
    }

    @SafeVarargs
    private static ServiceProcess launch(String module, Path logs, List<String>... args) {
        List<String> all = new ArrayList<>();
        for (List<String> part : args) {
            all.addAll(part);
        }
        ServiceProcess process = ServiceProcess.start(module, ServiceProcess.freePort(), logs, all);
        STARTED.add(process);
        return process;
    }

    private static boolean transactionCounterExists() throws Exception {
        return REDIS.execInContainer("redis-cli", "exists", RedisKeys.TRANSACTION_ID).getStdout().trim().equals("1");
    }

    private static void execRedis(String... command) {
        try {
            String[] full = new String[command.length + 1];
            full[0] = "redis-cli";
            System.arraycopy(command, 0, full, 1, command.length);
            REDIS.execInContainer(full);
        } catch (Exception e) {
            throw new IllegalStateException("redis-cli failed", e);
        }
    }

    // ---- the test --------------------------------------------------------------------------------

    @Test
    void everySimulatedSessionIsStoredBilledAnnouncedAndVisibleInTheApi() {
        try {
            verifyPipeline();
        } catch (Throwable failure) {
            STARTED.forEach(s -> System.err.println("---- tail of " + s.name() + " ----" + System.lineSeparator()
                    + s.logTail(25)));
            throw failure;
        }
    }

    private void verifyPipeline() {
        // 1. Everything the simulator did ends up as exactly N billed sessions, announced via the outbox.
        await().alias("all sessions billed and announced").atMost(Duration.ofSeconds(150))
                .pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
                    assertThat(count("SELECT count(*) FROM billing.charge_detail_record")).isEqualTo(EXPECTED_SESSIONS);
                    assertThat(count("SELECT count(*) FROM billing.outbox WHERE published_at IS NULL")).isZero();
                });

        // 2. The oracle: what each transaction should have delivered and cost, from the raw events.
        Map<String, Journey> journeys = journeysFromEventStream();
        assertThat(journeys).hasSize(EXPECTED_SESSIONS);

        // 3. What the system stored.
        List<Row> rows = db.query("""
                SELECT s.station_id, s.transaction_id, s.status, s.energy_wh AS session_wh,
                       c.session_id, c.energy_wh AS cdr_wh, c.idle_minutes, c.energy_amount, c.start_fee, c.idle_fee,
                       c.amount, c.currency, c.tariff_version
                FROM session.charging_session s JOIN billing.charge_detail_record c ON c.session_id = s.id
                ORDER BY s.station_id, s.transaction_id""", (rs, i) -> new Row(
                rs.getString("station_id"), rs.getLong("transaction_id"), rs.getString("status"),
                rs.getLong("session_wh"), rs.getObject("session_id", UUID.class), rs.getLong("cdr_wh"),
                rs.getInt("idle_minutes"), rs.getBigDecimal("energy_amount"), rs.getBigDecimal("start_fee"),
                rs.getBigDecimal("idle_fee"), rs.getBigDecimal("amount"), rs.getString("currency").trim(),
                rs.getInt("tariff_version")));

        assertThat(rows).as("one CDR per session, each session billed once").hasSize(EXPECTED_SESSIONS);
        assertThat(rows.stream().map(r -> r.station() + "#" + r.transactionId()).collect(Collectors.toSet()))
                .isEqualTo(journeys.keySet());
        assertThat(rows.stream().collect(Collectors.groupingBy(Row::station, Collectors.counting())))
                .hasSize(STATIONS).allSatisfy((station, n) -> assertThat(n).isEqualTo(SESSIONS_PER_STATION));

        BigDecimal expectedRevenue = BigDecimal.ZERO;
        long expectedEnergy = 0;
        for (Row row : rows) {
            Journey journey = journeys.get(row.station() + "#" + row.transactionId());
            long energy = journey.stopWh - journey.startWh;
            int idleMinutes = (int) Math.max(0, Duration.between(journey.lastMeterAt, journey.stoppedAt).toMinutes());
            BigDecimal expectedEnergyAmount = BigDecimal.valueOf(energy).movePointLeft(3).multiply(PRICE_PER_KWH)
                    .setScale(2, RoundingMode.HALF_UP);
            BigDecimal expectedIdleFee = IDLE_FEE_PER_MIN.multiply(BigDecimal.valueOf(idleMinutes))
                    .setScale(2, RoundingMode.HALF_UP);
            BigDecimal expectedAmount = expectedEnergyAmount.add(START_FEE.setScale(2)).add(expectedIdleFee);

            String which = row.station() + " tx " + row.transactionId();
            assertThat(energy).as(which + " delivered energy").isPositive();
            assertThat(row.status()).as(which + " status").isEqualTo("COMPLETED");
            assertThat(row.sessionWh()).as(which + " session energy").isEqualTo(energy);
            assertThat(row.cdrWh()).as(which + " CDR energy").isEqualTo(energy);
            assertThat(row.idleMinutes()).as(which + " idle minutes").isEqualTo(idleMinutes);
            assertThat(row.energyAmount()).as(which + " energy amount").isEqualByComparingTo(expectedEnergyAmount);
            assertThat(row.startFee()).as(which + " start fee").isEqualByComparingTo(START_FEE);
            assertThat(row.idleFee()).as(which + " idle fee").isEqualByComparingTo(expectedIdleFee);
            assertThat(row.amount()).as(which + " total").isEqualByComparingTo(expectedAmount);
            assertThat(row.amount().scale()).as(which + " scale").isEqualTo(2);
            assertThat(row.currency()).isEqualTo("EUR");
            assertThat(row.tariffVersion()).isEqualTo(1);
            expectedRevenue = expectedRevenue.add(expectedAmount);
            expectedEnergy += energy;
        }
        assertThat(count("SELECT count(*) FROM session.charging_session WHERE status <> 'COMPLETED'")).isZero();

        // 4. Every CDR was announced on billing.cdr-created, once, with the stored amount.
        Map<String, JsonNode> announced = new HashMap<>();
        try (KafkaConsumer<String, String> consumer = consumer(Topics.CDR_CREATED)) {
            await().alias("all CDRs announced").atMost(Duration.ofSeconds(30)).until(() -> {
                consumer.poll(Duration.ofMillis(300)).forEach(r -> announced.put(r.key(), parse(r)));
                return announced.size() >= EXPECTED_SESSIONS;
            });
        }
        assertThat(announced).hasSize(EXPECTED_SESSIONS);
        for (Row row : rows) {
            JsonNode event = announced.get(row.sessionId().toString());
            assertThat(event).as("announcement for " + row.sessionId()).isNotNull();
            assertThat(event.get("amount").decimalValue()).isEqualByComparingTo(row.amount());
            assertThat(event.get("energyWh").asLong()).isEqualTo(row.cdrWh());
            assertThat(event.get("currency").asText()).isEqualTo("EUR");
        }

        // 5. Nothing was dead-lettered.
        assertThat(recordsOn(Topics.dlt(Topics.STATION_EVENTS))).isEmpty();
        assertThat(recordsOn(Topics.dlt(Topics.SESSION_COMPLETED))).isEmpty();

        // 6. The API shows the same picture.
        BigDecimal revenue = expectedRevenue;
        long energyTotal = expectedEnergy;
        await().alias("API reflects the final state").atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            JsonNode stats = json(api.get("/api/stats/summary"));
            assertThat(stats.at("/sessions/total").asInt()).isEqualTo(EXPECTED_SESSIONS);
            assertThat(stats.at("/sessions/completed").asInt()).isEqualTo(EXPECTED_SESSIONS);
            assertThat(stats.at("/sessions/active").asInt()).isZero();
            assertThat(stats.get("cdrCount").asInt()).isEqualTo(EXPECTED_SESSIONS);
            assertThat(stats.get("totalEnergyWh").asLong()).isEqualTo(energyTotal);
            assertThat(stats.at("/revenue/0/currency").asText()).isEqualTo("EUR");
            assertThat(stats.at("/revenue/0/amount").decimalValue()).isEqualByComparingTo(revenue);
            assertThat(stats.get("stationsKnown").asInt()).isEqualTo(STATIONS);
            assertThat(stats.get("stationsOnline").asInt()).isEqualTo(STATIONS);
        });
        JsonNode cdrs = json(api.get("/api/cdrs?size=100"));
        assertThat(cdrs.get("totalItems").asInt()).isEqualTo(EXPECTED_SESSIONS);
        JsonNode sessions = json(api.get("/api/sessions?stationId=CF-001"));
        assertThat(sessions.get("totalItems").asInt()).isEqualTo(SESSIONS_PER_STATION);
        JsonNode stations = json(api.get("/api/stations"));
        assertThat(stations).hasSize(STATIONS);
        stations.forEach(station -> {
            assertThat(station.get("online").asBoolean()).isTrue();
            assertThat(station.get("status").asText()).isEqualTo("AVAILABLE");
            assertThat(station.get("activeSessionId").isMissingNode() || station.get("activeSessionId").isNull())
                    .as("no running session left on " + station.get("id").asText()).isTrue();
        });
    }

    // ---- the oracle: reconstruct each transaction from the gateway's raw event stream -----------

    /** What the gateway published about one transaction. */
    private static final class Journey {
        long startWh;
        long stopWh;
        Instant lastMeterAt = Instant.MIN;
        Instant stoppedAt;
    }

    private Map<String, Journey> journeysFromEventStream() {
        List<StationEvent> events = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = consumer(Topics.STATION_EVENTS)) {
            await().alias("all transactions visible on the event topic").atMost(Duration.ofSeconds(30)).until(() -> {
                consumer.poll(Duration.ofMillis(300)).forEach(r -> events.add(parseEvent(r)));
                return events.stream().filter(TransactionStopped.class::isInstance).count() >= EXPECTED_SESSIONS;
            });
        }
        Map<String, Journey> journeys = new HashMap<>();
        for (StationEvent event : events) {
            switch (event) {
                case TransactionStarted e -> journey(journeys, e.stationId(), e.transactionId()).startWh = e.meterStartWh();
                case MeterValuesReceived e -> {
                    if (e.transactionId() != null) {
                        Journey j = journey(journeys, e.stationId(), e.transactionId());
                        if (e.occurredAt().isAfter(j.lastMeterAt)) {
                            j.lastMeterAt = e.occurredAt();
                        }
                    }
                }
                case TransactionStopped e -> {
                    Journey j = journey(journeys, e.stationId(), e.transactionId());
                    j.stopWh = e.meterStopWh();
                    j.stoppedAt = e.occurredAt();
                }
                default -> { }
            }
        }
        return journeys;
    }

    private static Journey journey(Map<String, Journey> journeys, String station, long transactionId) {
        return journeys.computeIfAbsent(station + "#" + transactionId, k -> new Journey());
    }

    // ---- small helpers ---------------------------------------------------------------------------

    private record Row(String station, long transactionId, String status, long sessionWh, UUID sessionId, long cdrWh,
                       int idleMinutes, BigDecimal energyAmount, BigDecimal startFee, BigDecimal idleFee,
                       BigDecimal amount, String currency, int tariffVersion) {
    }

    private static int count(String sql) {
        Integer value = db.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }

    private static KafkaConsumer<String, String> consumer(String topic) {
        var consumer = new KafkaConsumer<String, String>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "e2e-" + topic + "-" + System.nanoTime(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
        consumer.subscribe(List.of(topic));
        return consumer;
    }

    private static Set<String> recordsOn(String topic) {
        Set<String> values = new java.util.HashSet<>();
        try (KafkaConsumer<String, String> consumer = consumer(topic)) {
            for (int i = 0; i < 4; i++) { // a few polls: the first ones may only join the group
                consumer.poll(Duration.ofMillis(750)).forEach(r -> values.add(r.value()));
            }
        }
        return values;
    }

    private static JsonNode parse(ConsumerRecord<String, String> record) {
        return json(record.value());
    }

    private static StationEvent parseEvent(ConsumerRecord<String, String> record) {
        try {
            return ChargeFlowJson.mapper().readValue(record.value(), StationEvent.class);
        } catch (Exception e) {
            throw new IllegalStateException("Unreadable event: " + record.value(), e);
        }
    }

    private static JsonNode json(String text) {
        try {
            return ChargeFlowJson.mapper().readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException("Not JSON: " + text, e);
        }
    }
}
