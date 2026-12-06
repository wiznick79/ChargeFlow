package dev.chargeflow.api;

import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import dev.chargeflow.common.RedisKeys;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The API against real Postgres and Redis. The other services' tables are created by running
 * their own Flyway migrations, so a schema change that breaks the API's queries fails this test.
 */
@Testcontainers
@SpringBootTest(properties = "spring.flyway.enabled=false")
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ApiIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final String S1 = "11111111-1111-1111-1111-111111111111"; // CF-401 completed, 5 kWh
    static final String S2 = "22222222-2222-2222-2222-222222222222"; // CF-401 completed, 3 kWh
    static final String S3 = "33333333-3333-3333-3333-333333333333"; // CF-402 active, 1.2 kWh so far

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&readOnlyMode=always");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcClient jdbc;

    @BeforeAll
    static void seed() {
        var admin = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        // The tables belong to session-service and billing-service: create them with their migrations.
        migrate(admin, "session", "../session-service/src/main/resources/db/migration");
        migrate(admin, "billing", "../billing-service/src/main/resources/db/migration");
        migrate(admin, "anomaly", "../anomaly-service/src/main/resources/db/migration");

        var sql = new JdbcTemplate(admin);
        sql.update("""
                INSERT INTO session.charging_session
                    (id, station_id, transaction_id, connector_id, id_tag, status, started_at, stopped_at,
                     meter_start_wh, meter_stop_wh, energy_wh) VALUES
                ('%s', 'CF-401', 1, 1, 'CARD-001', 'COMPLETED', '2026-03-01T10:00:00Z', '2026-03-01T10:30:00Z', 1000, 6000, 5000),
                ('%s', 'CF-401', 2, 1, 'CARD-002', 'COMPLETED', '2026-03-02T10:00:00Z', '2026-03-02T10:30:00Z', 6000, 9000, 3000),
                ('%s', 'CF-402', 3, 2, 'CARD-001', 'ACTIVE',    '2026-03-03T09:00:00Z', NULL,                  500, NULL, 1200)
                """.formatted(S1, S2, S3));
        sql.update("""
                INSERT INTO session.charging_session (id, station_id, transaction_id, status, stopped_at, meter_stop_wh)
                VALUES (gen_random_uuid(), 'CF-402', 4, 'INCOMPLETE', '2026-03-03T08:00:00Z', 777)""");
        // 25 more sessions for pagination: CF-403, one per hour from 2026-04-01T01:00Z, 1 kWh each
        sql.update("""
                INSERT INTO session.charging_session
                    (id, station_id, transaction_id, connector_id, id_tag, status, started_at, stopped_at,
                     meter_start_wh, meter_stop_wh, energy_wh)
                SELECT gen_random_uuid(), 'CF-403', 100 + g, 1, 'CARD-001', 'COMPLETED', ts, ts + interval '30 minutes',
                       0, 1000, 1000
                FROM (SELECT g, timestamptz '2026-04-01T00:00:00Z' + g * interval '1 hour' AS ts
                      FROM generate_series(1, 25) g) t""");

        sql.update("""
                INSERT INTO billing.tariff (version, price_per_kwh, start_fee, idle_fee_per_min, currency, valid_from)
                VALUES (1, 0.4000, 1.00, 0.1000, 'EUR', '2020-01-01T00:00:00Z')""");
        sql.update("""
                INSERT INTO billing.charge_detail_record
                    (id, session_id, station_id, id_tag, started_at, stopped_at, energy_wh, idle_minutes,
                     energy_amount, start_fee, idle_fee, amount, currency, tariff_version) VALUES
                (gen_random_uuid(), '%s', 'CF-401', 'CARD-001', '2026-03-01T10:00:00Z', '2026-03-01T10:30:00Z', 5000, 0, 2.00, 1.00, 0.00, 3.00, 'EUR', 1),
                (gen_random_uuid(), '%s', 'CF-401', 'CARD-002', '2026-03-02T10:00:00Z', '2026-03-02T10:30:00Z', 3000, 0, 1.20, 1.00, 0.00, 2.20, 'EUR', 1),
                (gen_random_uuid(), gen_random_uuid(), 'CF-403', 'CARD-001', '2026-03-05T10:00:00Z', '2026-03-05T10:30:00Z', 1000, 0, 0.50, 0.50, 0.50, 1.50, 'USD', 1)
                """.formatted(S1, S2));

        // Findings as anomaly-service writes them: 8 IMPLAUSIBLE_POWER (hourly from 2026-05-01T01:00Z), then
        // 3 OVERLAPPING_CARD_USE and 1 IDLE_ZERO_ENERGY on 2026-05-02
        sql.update("""
                INSERT INTO anomaly.anomaly (id, session_id, rule, severity, detail, detected_at)
                SELECT gen_random_uuid(), gen_random_uuid(), 'IMPLAUSIBLE_POWER', 'HIGH',
                       jsonb_build_object('averagePowerKw', 400 + g, 'limitKw', 350),
                       timestamptz '2026-05-01T00:00:00Z' + g * interval '1 hour'
                FROM generate_series(1, 8) g""");
        sql.update("""
                INSERT INTO anomaly.anomaly (id, session_id, rule, severity, detail, detected_at) VALUES
                (gen_random_uuid(), gen_random_uuid(), 'OVERLAPPING_CARD_USE', 'HIGH', '{"idTag":"CARD-001","otherSessions":[{"stationId":"CF-401"}]}', '2026-05-02T10:00:00Z'),
                (gen_random_uuid(), gen_random_uuid(), 'OVERLAPPING_CARD_USE', 'HIGH', '{"idTag":"CARD-002"}', '2026-05-02T11:00:00Z'),
                (gen_random_uuid(), gen_random_uuid(), 'OVERLAPPING_CARD_USE', 'HIGH', '{"idTag":"CARD-003"}', '2026-05-02T12:00:00Z'),
                (gen_random_uuid(), gen_random_uuid(), 'IDLE_ZERO_ENERGY', 'MEDIUM', '{"durationSeconds":3600}', '2026-05-02T13:00:00Z')""");

        // Live state as session-service writes it
        var connection = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connection.afterPropertiesSet();
        var redis = new StringRedisTemplate(connection);
        redis.opsForSet().add(RedisKeys.STATIONS, "CF-401", "CF-402", "CF-403");
        redis.opsForHash().putAll(RedisKeys.station("CF-401"), Map.of(
                "status", "AVAILABLE", "vendor", "Acme", "model", "AC22", "lastSeen", "2026-03-05T12:00:00Z",
                "connector.1.status", "AVAILABLE"));
        redis.opsForHash().putAll(RedisKeys.station("CF-402"), Map.of(
                "status", "AVAILABLE", "connector.2.status", "CHARGING", "connector.2.session", S3,
                "connector.2.powerW", "7200", "latestPowerW", "7200", "latestEnergyWh", "1700",
                "activeSessionId", S3));
        redis.opsForHash().putAll(RedisKeys.station("CF-403"), Map.of("status", "FAULTED"));
        redis.opsForValue().set(RedisKeys.stationOnline("CF-401"), "1", Duration.ofHours(1));
        redis.opsForValue().set(RedisKeys.stationOnline("CF-402"), "1", Duration.ofHours(1)); // CF-403: offline
        connection.destroy();
    }

    private static void migrate(DriverManagerDataSource dataSource, String schema, String location) {
        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).createSchemas(true)
                .locations("filesystem:" + location).load().migrate();
    }

    @Test
    void prometheusEndpointIsExposed() throws Exception {
        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("jvm_memory_used_bytes")));
    }

    // ---- stations ------------------------------------------------------------------------------

    @Test
    void stationsAreListedWithLiveOnlineStateAndConnectors() throws Exception {
        mvc.perform(get("/api/stations"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].id").value("CF-401"))
                .andExpect(jsonPath("$[0].online").value(true))
                .andExpect(jsonPath("$[0].vendor").value("Acme"))
                .andExpect(jsonPath("$[1].id").value("CF-402"))
                .andExpect(jsonPath("$[1].online").value(true))
                .andExpect(jsonPath("$[1].latestPowerW").value(7200))
                .andExpect(jsonPath("$[1].activeSessionId").value(S3))
                .andExpect(jsonPath("$[1].connectors[0].id").value(2))
                .andExpect(jsonPath("$[1].connectors[0].status").value("CHARGING"))
                .andExpect(jsonPath("$[1].connectors[0].powerW").value(7200))
                .andExpect(jsonPath("$[2].id").value("CF-403"))
                .andExpect(jsonPath("$[2].online").value(false))
                .andExpect(jsonPath("$[2].status").value("FAULTED"));
    }

    @Test
    void stationDetailsIncludeTheRunningSessionFromTheDatabase() throws Exception {
        mvc.perform(get("/api/stations/CF-402"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.station.id").value("CF-402"))
                .andExpect(jsonPath("$.activeSessions.length()").value(1))
                .andExpect(jsonPath("$.activeSessions[0].id").value(S3))
                .andExpect(jsonPath("$.activeSessions[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.activeSessions[0].energyWh").value(1200));

        mvc.perform(get("/api/stations/CF-401"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeSessions").isEmpty());
    }

    @Test
    void unknownStationIs404() throws Exception {
        mvc.perform(get("/api/stations/NOPE"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    // ---- sessions ------------------------------------------------------------------------------

    @Test
    void sessionsArePagedNewestFirst() throws Exception {
        mvc.perform(get("/api/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(20))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalItems").value(29))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items[0].stationId").value("CF-403"))
                .andExpect(jsonPath("$.items[0].startedAt").value("2026-04-02T01:00:00Z"));

        // page 2: the remaining 9; the INCOMPLETE session (start never seen) sorts last
        mvc.perform(get("/api/sessions").param("page", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(9))
                .andExpect(jsonPath("$.items[8].status").value("INCOMPLETE"))
                .andExpect(jsonPath("$.items[8].startedAt").doesNotExist());

        mvc.perform(get("/api/sessions").param("page", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.totalItems").value(29));
    }

    @Test
    void sessionsCanBeFilteredByStationAndTime() throws Exception {
        mvc.perform(get("/api/sessions").param("stationId", "CF-401"))
                .andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.items[0].id").value(S2))
                .andExpect(jsonPath("$.items[1].id").value(S1));

        // from inclusive, to exclusive: only March 2 and March 3 start in [03-02, 03-04)
        mvc.perform(get("/api/sessions").param("from", "2026-03-02T00:00:00Z").param("to", "2026-03-04T00:00:00Z"))
                .andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.items[0].id").value(S3))
                .andExpect(jsonPath("$.items[1].id").value(S2));

        mvc.perform(get("/api/sessions").param("stationId", "CF-403").param("size", "10").param("page", "2"))
                .andExpect(jsonPath("$.items.length()").value(5))
                .andExpect(jsonPath("$.totalPages").value(3));

        mvc.perform(get("/api/sessions").param("stationId", "CF-401").param("from", "2026-03-02T00:00:00Z"))
                .andExpect(jsonPath("$.totalItems").value(1));
    }

    @Test
    void aStationFilterIsABoundParameterNotSqlText() throws Exception {
        mvc.perform(get("/api/sessions").param("stationId", "CF-401' OR '1'='1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(0));
    }

    // ---- CDRs ----------------------------------------------------------------------------------

    @Test
    void cdrsAreListedNewestFirstWithTheirBreakdown() throws Exception {
        mvc.perform(get("/api/cdrs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(3))
                .andExpect(jsonPath("$.items[0].stationId").value("CF-403"))
                .andExpect(jsonPath("$.items[0].amount").value(1.5))
                .andExpect(jsonPath("$.items[0].currency").value("USD"))
                .andExpect(jsonPath("$.items[1].sessionId").value(S2))
                .andExpect(jsonPath("$.items[1].energyAmount").value(1.2))
                .andExpect(jsonPath("$.items[1].startFee").value(1.0))
                .andExpect(jsonPath("$.items[1].amount").value(2.2))
                .andExpect(jsonPath("$.items[1].tariffVersion").value(1));
    }

    @Test
    void cdrsCanBeFilteredByEndTimeAndStation() throws Exception {
        mvc.perform(get("/api/cdrs").param("from", "2026-03-01T00:00:00Z").param("to", "2026-03-02T00:00:00Z"))
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].sessionId").value(S1));

        mvc.perform(get("/api/cdrs").param("stationId", "CF-401").param("size", "1"))
                .andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items.length()").value(1));
    }

    // ---- anomalies -----------------------------------------------------------------------------

    @Test
    void anomaliesArePagedNewestFirstWithTheirDetail() throws Exception {
        mvc.perform(get("/api/anomalies"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(12))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.items.length()").value(12))
                .andExpect(jsonPath("$.items[0].rule").value("IDLE_ZERO_ENERGY"))
                .andExpect(jsonPath("$.items[0].severity").value("MEDIUM"))
                .andExpect(jsonPath("$.items[0].detail.durationSeconds").value(3600))
                .andExpect(jsonPath("$.items[0].detectedAt").value("2026-05-02T13:00:00Z"))
                .andExpect(jsonPath("$.items[0].explanation").doesNotExist())
                .andExpect(jsonPath("$.items[4].rule").value("IMPLAUSIBLE_POWER"))
                .andExpect(jsonPath("$.items[4].detail.averagePowerKw").value(408));

        mvc.perform(get("/api/anomalies").param("size", "5").param("page", "2"))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.totalPages").value(3))
                .andExpect(jsonPath("$.items[1].detail.averagePowerKw").value(401));   // the oldest

        mvc.perform(get("/api/anomalies").param("page", "9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.totalItems").value(12));
    }

    @Test
    void anomaliesCanBeFilteredByRuleAndTime() throws Exception {
        mvc.perform(get("/api/anomalies").param("rule", "IMPLAUSIBLE_POWER").param("size", "3"))
                .andExpect(jsonPath("$.totalItems").value(8))
                .andExpect(jsonPath("$.totalPages").value(3))
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[0].rule").value("IMPLAUSIBLE_POWER"));
        mvc.perform(get("/api/anomalies").param("rule", "OVERLAPPING_CARD_USE"))
                .andExpect(jsonPath("$.totalItems").value(3))
                .andExpect(jsonPath("$.items[2].detail.otherSessions[0].stationId").value("CF-401"));
        mvc.perform(get("/api/anomalies").param("rule", "NO_SUCH_RULE"))
                .andExpect(jsonPath("$.totalItems").value(0));

        // from inclusive, to exclusive: 11:00 and 12:00 on 2026-05-02
        mvc.perform(get("/api/anomalies").param("from", "2026-05-02T11:00:00Z").param("to", "2026-05-02T13:00:00Z"))
                .andExpect(jsonPath("$.totalItems").value(2));
        // detected at 01:00, 02:00 and 03:00 (04:00 excluded)
        mvc.perform(get("/api/anomalies").param("rule", "IMPLAUSIBLE_POWER").param("to", "2026-05-01T04:00:00Z"))
                .andExpect(jsonPath("$.totalItems").value(3));
    }

    @Test
    void aRuleFilterIsABoundParameterNotSqlText() throws Exception {
        mvc.perform(get("/api/anomalies").param("rule", "IMPLAUSIBLE_POWER' OR '1'='1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(0));
    }

    // ---- stats ---------------------------------------------------------------------------------

    @Test
    void summaryTotalsSessionsEnergyRevenueAndOnlineStations() throws Exception {
        mvc.perform(get("/api/stats/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalEnergyWh").value(33_000))      // 5000 + 3000 + 25 × 1000, completed only
                .andExpect(jsonPath("$.sessions.total").value(29))
                .andExpect(jsonPath("$.sessions.active").value(1))
                .andExpect(jsonPath("$.sessions.completed").value(27))
                .andExpect(jsonPath("$.sessions.incomplete").value(1))
                .andExpect(jsonPath("$.cdrCount").value(3))
                .andExpect(jsonPath("$.revenue.length()").value(2))        // never summed across currencies
                .andExpect(jsonPath("$.revenue[0].currency").value("EUR"))
                .andExpect(jsonPath("$.revenue[0].amount").value(5.2))
                .andExpect(jsonPath("$.revenue[1].currency").value("USD"))
                .andExpect(jsonPath("$.revenue[1].amount").value(1.5))
                .andExpect(jsonPath("$.stationsOnline").value(2))
                .andExpect(jsonPath("$.stationsKnown").value(3));
    }

    // ---- docs, dashboard, safety ---------------------------------------------------------------

    @Test
    void openApiDocumentDescribesTheEndpoints() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("ChargeFlow API"))
                .andExpect(jsonPath("$.paths['/api/stations']").exists())
                .andExpect(jsonPath("$.paths['/api/stations/{id}']").exists())
                .andExpect(jsonPath("$.paths['/api/sessions']").exists())
                .andExpect(jsonPath("$.paths['/api/cdrs']").exists())
                .andExpect(jsonPath("$.paths['/api/anomalies']").exists())
                .andExpect(jsonPath("$.paths['/api/anomalies'].get.parameters[?(@.name=='rule')]").exists())
                .andExpect(jsonPath("$.paths['/api/stats/summary']").exists())
                .andExpect(jsonPath("$.paths['/api/sessions'].get.parameters[?(@.name=='stationId')]").exists());
    }

    @Test
    void theDashboardIsServedAsStaticContent() throws Exception {
        mvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("<title>ChargeFlow</title>")));
        mvc.perform(get("/app.js")).andExpect(status().isOk());
        mvc.perform(get("/style.css")).andExpect(status().isOk());
    }

    @Test
    void healthReportsDatabaseAndRedis() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void theApiConnectionCannotWrite() {
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM billing.charge_detail_record").update())
                .hasMessageContaining("read-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM anomaly.anomaly").update())
                .hasMessageContaining("read-only");
        assertThat(jdbc.sql("SELECT count(*) FROM billing.charge_detail_record").query(Long.class).single())
                .isEqualTo(3L);
    }
}
