package dev.chargeflow.ocpi;

import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.web.auth.TokenAuthProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The OCPI interface against real Postgres and Redis, with token authentication on (OCPI always needs
 * a token). The billing and session tables are created by those services' own Flyway migrations, the
 * {@code ocpi} schema by this service's.
 */
@Testcontainers
@SpringBootTest(properties = {
        "chargeflow.auth.enabled=true",
        "chargeflow.ocpi.country-code=NL",
        "chargeflow.ocpi.party-id=CFL"})
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OcpiApiIT {

    static final String TOKEN = "ocpi-partner-token";
    static final String AUTH = "Token " + Base64.getEncoder().encodeToString(TOKEN.getBytes(StandardCharsets.UTF_8));

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        // one source for the whole list: a list binds from a single property source
        registry.add("chargeflow.auth.tokens[0].name", () -> "partner");
        registry.add("chargeflow.auth.tokens[0].roles", () -> "read");
        registry.add("chargeflow.auth.tokens[0].sha256", () -> TokenAuthProperties.sha256Hex(TOKEN));
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    MeterRegistry meters;

    @BeforeAll
    static void seed() {
        var admin = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        migrate(admin, "session", "../session-service/src/main/resources/db/migration");
        migrate(admin, "billing", "../billing-service/src/main/resources/db/migration");
        migrate(admin, "ocpi", "src/main/resources/db/migration");

        var sql = new JdbcTemplate(admin);
        sql.update("""
                INSERT INTO ocpi.station_location
                    (station_id, name, address, city, postal_code, country, latitude, longitude, time_zone, last_updated) VALUES
                ('CF-001', 'Depot North', 'Beispielweg 1',  'Berlin', '10115', 'DEU', 52.520008, 13.404954, 'Europe/Berlin', '2026-01-01T00:00:00Z'),
                ('CF-002', 'Depot South', 'Musterallee 12', 'Berlin', '10117', 'DEU', 52.510000, 13.390000, 'Europe/Berlin', '2026-02-01T00:00:00Z'),
                ('CF-003', NULL,          'Probestrasse 7', 'Berlin', NULL,    'DEU', 52.500000, 13.420000, 'Europe/Berlin', '2026-03-01T00:00:00Z')
                """);
        sql.update("""
                INSERT INTO session.charging_session
                    (id, station_id, transaction_id, connector_id, id_tag, status, started_at, stopped_at,
                     meter_start_wh, meter_stop_wh, energy_wh) VALUES
                ('11111111-1111-1111-1111-111111111111', 'CF-001', 1, 2, 'CARD-001', 'COMPLETED', '2026-03-01T10:00:00Z', '2026-03-01T11:30:00Z', 0, 12345, 12345),
                ('22222222-2222-2222-2222-222222222222', 'CF-001', 2, 1, 'CARD-002', 'COMPLETED', '2026-03-02T10:00:00Z', '2026-03-02T10:30:00Z', 0, 3000, 3000),
                ('33333333-3333-3333-3333-333333333333', 'CF-002', 3, 1, 'CARD-001', 'COMPLETED', '2026-03-03T10:00:00Z', '2026-03-03T10:30:00Z', 0, 1000, 1000),
                ('44444444-4444-4444-4444-444444444444', 'CF-999', 4, 1, 'CARD-003', 'COMPLETED', '2026-03-02T11:00:00Z', '2026-03-02T11:30:00Z', 0, 2000, 2000)
                """);
        sql.update("""
                INSERT INTO billing.tariff (version, price_per_kwh, start_fee, idle_fee_per_min, currency, valid_from)
                VALUES (1, 0.4000, 1.00, 0.1000, 'EUR', '2020-01-01T00:00:00Z')""");
        sql.update("""
                INSERT INTO billing.charge_detail_record
                    (id, session_id, station_id, id_tag, started_at, stopped_at, energy_wh, idle_minutes,
                     energy_amount, start_fee, idle_fee, amount, currency, tariff_version, created_at) VALUES
                ('aaaaaaaa-0000-0000-0000-000000000001', '11111111-1111-1111-1111-111111111111', 'CF-001', 'CARD-001',
                 '2026-03-01T10:00:00Z', '2026-03-01T11:30:00Z', 12345, 0, 4.94, 1.00, 0.00, 5.94, 'EUR', 1, '2026-03-01T11:30:05Z'),
                ('aaaaaaaa-0000-0000-0000-000000000002', '22222222-2222-2222-2222-222222222222', 'CF-001', 'CARD-002',
                 '2026-03-02T10:00:00Z', '2026-03-02T10:30:00Z', 3000, 0, 1.20, 1.00, 0.00, 2.20, 'EUR', 1, '2026-03-02T10:30:05Z'),
                ('aaaaaaaa-0000-0000-0000-000000000003', '33333333-3333-3333-3333-333333333333', 'CF-002', 'CARD-001',
                 '2026-03-03T10:00:00Z', '2026-03-03T10:30:00Z', 1000, 0, 0.40, 1.00, 0.00, 1.40, 'EUR', 1, '2026-03-03T10:30:05Z'),
                ('aaaaaaaa-0000-0000-0000-000000000004', '44444444-4444-4444-4444-444444444444', 'CF-999', 'CARD-003',
                 '2026-03-02T11:00:00Z', '2026-03-02T11:30:00Z', 2000, 0, 0.80, 1.00, 0.00, 1.80, 'EUR', 1, '2026-03-02T11:30:05Z')
                """);

        var connection = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connection.afterPropertiesSet();
        var redis = new StringRedisTemplate(connection);
        redis.opsForSet().add(RedisKeys.STATIONS, "CF-001", "CF-002");
        redis.opsForHash().putAll(RedisKeys.station("CF-001"), Map.of(
                "status", "AVAILABLE", "connector.0.status", "AVAILABLE",
                "connector.1.status", "AVAILABLE", "connector.2.status", "CHARGING", "connector.2.powerW", "7200"));
        redis.opsForHash().putAll(RedisKeys.station("CF-002"), Map.of("connector.1.status", "FAULTED"));
        redis.opsForValue().set(RedisKeys.stationOnline("CF-001"), "1", Duration.ofHours(1));
        redis.opsForValue().set(RedisKeys.stationOnline("CF-002"), "1", Duration.ofHours(1));
        connection.destroy();
    }

    private static void migrate(DriverManagerDataSource dataSource, String schema, String location) {
        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).createSchemas(true)
                .locations("filesystem:" + location).load().migrate();
    }

    static MockHttpServletRequestBuilder ocpi(String uri) {
        return get(uri).header("Authorization", AUTH);
    }

    // ---- versions --------------------------------------------------------------------------------

    @Test
    void versionsListsTwoTwoOneWithItsDetailsUrl() throws Exception {
        mvc.perform(ocpi("/ocpi/versions"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.status_code").value(1000))
                .andExpect(jsonPath("$.status_message").value("Success"))
                .andExpect(jsonPath("$.timestamp", notNullValue()))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].version").value("2.2.1"))
                .andExpect(jsonPath("$.data[0].url").value("http://localhost/ocpi/2.2.1"));
    }

    @Test
    void versionDetailsListTheSenderEndpoints() throws Exception {
        mvc.perform(ocpi("/ocpi/2.2.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status_code").value(1000))
                .andExpect(jsonPath("$.data.version").value("2.2.1"))
                .andExpect(jsonPath("$.data.endpoints.length()").value(2))
                .andExpect(jsonPath("$.data.endpoints[0].identifier").value("cdrs"))
                .andExpect(jsonPath("$.data.endpoints[0].role").value("SENDER"))
                .andExpect(jsonPath("$.data.endpoints[0].url").value("http://localhost/ocpi/cpo/2.2.1/cdrs"))
                .andExpect(jsonPath("$.data.endpoints[1].identifier").value("locations"))
                .andExpect(jsonPath("$.data.endpoints[1].url").value("http://localhost/ocpi/cpo/2.2.1/locations"));
    }

    @Test
    void requestAndCorrelationIdsAreEchoed() throws Exception {
        mvc.perform(ocpi("/ocpi/versions").header("X-Request-ID", "req-1").header("X-Correlation-ID", "corr-1"))
                .andExpect(header().string("X-Request-ID", "req-1"))
                .andExpect(header().string("X-Correlation-ID", "corr-1"));
    }

    // ---- locations -------------------------------------------------------------------------------

    @Test
    void locationsHaveOneEvseWithOneConnectorPerKnownConnector() throws Exception {
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/locations"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Total-Count", "3"))
                .andExpect(header().string("X-Limit", "50"))
                .andExpect(header().doesNotExist("Link"))
                .andExpect(jsonPath("$.status_code").value(1000))
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].country_code").value("NL"))
                .andExpect(jsonPath("$.data[0].party_id").value("CFL"))
                .andExpect(jsonPath("$.data[0].id").value("CF-001"))
                .andExpect(jsonPath("$.data[0].publish").value(true))
                .andExpect(jsonPath("$.data[0].name").value("Depot North"))
                .andExpect(jsonPath("$.data[0].address").value("Beispielweg 1"))
                .andExpect(jsonPath("$.data[0].city").value("Berlin"))
                .andExpect(jsonPath("$.data[0].postal_code").value("10115"))
                .andExpect(jsonPath("$.data[0].country").value("DEU"))
                .andExpect(jsonPath("$.data[0].coordinates.latitude").value("52.520008"))
                .andExpect(jsonPath("$.data[0].coordinates.longitude").value("13.404954"))
                .andExpect(jsonPath("$.data[0].time_zone").value("Europe/Berlin"))
                .andExpect(jsonPath("$.data[0].last_updated").value("2026-01-01T00:00:00Z"))
                // connector 0 is the station itself, not an EVSE
                .andExpect(jsonPath("$.data[0].evses.length()").value(2))
                .andExpect(jsonPath("$.data[0].evses[0].uid").value("CF-001-1"))
                .andExpect(jsonPath("$.data[0].evses[0].evse_id").value("NL*CFL*ECF*001*1"))
                .andExpect(jsonPath("$.data[0].evses[0].status").value("AVAILABLE"))
                .andExpect(jsonPath("$.data[0].evses[0].connectors.length()").value(1))
                .andExpect(jsonPath("$.data[0].evses[0].connectors[0].id").value("1"))
                .andExpect(jsonPath("$.data[0].evses[0].connectors[0].standard").value("IEC_62196_T2"))
                .andExpect(jsonPath("$.data[0].evses[0].connectors[0].format").value("SOCKET"))
                .andExpect(jsonPath("$.data[0].evses[0].connectors[0].power_type").value("AC_3_PHASE"))
                .andExpect(jsonPath("$.data[0].evses[0].connectors[0].max_voltage").value(400))
                .andExpect(jsonPath("$.data[0].evses[0].connectors[0].max_amperage").value(32))
                .andExpect(jsonPath("$.data[0].evses[1].uid").value("CF-001-2"))
                .andExpect(jsonPath("$.data[0].evses[1].status").value("CHARGING"))
                .andExpect(jsonPath("$.data[1].id").value("CF-002"))
                .andExpect(jsonPath("$.data[1].evses[0].status").value("OUTOFORDER"))
                // a location without live state has no EVSEs yet; absent optional fields are left out
                .andExpect(jsonPath("$.data[2].id").value("CF-003"))
                .andExpect(jsonPath("$.data[2].evses.length()").value(0))
                .andExpect(jsonPath("$.data[2].name").doesNotExist())
                .andExpect(jsonPath("$.data[2].postal_code").doesNotExist());
    }

    @Test
    void oneLocationById() throws Exception {
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/locations/CF-002"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status_code").value(1000))
                .andExpect(jsonPath("$.data.id").value("CF-002"))
                .andExpect(jsonPath("$.data.evses[0].uid").value("CF-002-1"));
    }

    @Test
    void anUnknownLocationIs404WithUnknownLocationStatus() throws Exception {
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/locations/CF-404"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status_code").value(2003))
                .andExpect(jsonPath("$.timestamp", notNullValue()));
    }

    @Test
    void locationsAreFilteredOnLastUpdatedFromInclusiveToExclusive() throws Exception {
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/locations")
                        .param("date_from", "2026-02-01T00:00:00Z").param("date_to", "2026-03-01T00:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Total-Count", "1"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("CF-002"));
    }

    // ---- cdrs ------------------------------------------------------------------------------------

    @Test
    void cdrsArePagedWithANextLink() throws Exception {
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/cdrs").param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Total-Count", "3"))
                .andExpect(header().string("X-Limit", "2"))
                .andExpect(header().string("Link",
                        "<http://localhost/ocpi/cpo/2.2.1/cdrs?limit=2&offset=2>; rel=\"next\""))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value("aaaaaaaa-0000-0000-0000-000000000001"))
                .andExpect(jsonPath("$.data[1].id").value("aaaaaaaa-0000-0000-0000-000000000002"));

        mvc.perform(ocpi("/ocpi/cpo/2.2.1/cdrs").param("limit", "2").param("offset", "2"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Total-Count", "3"))
                .andExpect(header().doesNotExist("Link"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("aaaaaaaa-0000-0000-0000-000000000003"));
    }

    @Test
    void theNextLinkKeepsTheDateFilter() throws Exception {
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/cdrs").param("date_from", "2026-03-01T00:00:00Z").param("limit", "1"))
                .andExpect(header().string("Link", containsString("date_from=2026-03-01T00:00:00Z")))
                .andExpect(header().string("Link", containsString("offset=1")));
    }

    @Test
    void aCdrIsMappedToOcpi() throws Exception {
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/cdrs").param("limit", "1"))
                .andExpect(jsonPath("$.data[0].country_code").value("NL"))
                .andExpect(jsonPath("$.data[0].party_id").value("CFL"))
                .andExpect(jsonPath("$.data[0].start_date_time").value("2026-03-01T10:00:00Z"))
                .andExpect(jsonPath("$.data[0].end_date_time").value("2026-03-01T11:30:00Z"))
                .andExpect(jsonPath("$.data[0].session_id").value("11111111-1111-1111-1111-111111111111"))
                .andExpect(jsonPath("$.data[0].cdr_token.uid").value("CARD-001"))
                .andExpect(jsonPath("$.data[0].cdr_token.contract_id").value("CARD-001"))
                .andExpect(jsonPath("$.data[0].cdr_token.type").value("RFID"))
                .andExpect(jsonPath("$.data[0].auth_method").value("WHITELIST"))
                .andExpect(jsonPath("$.data[0].cdr_location.id").value("CF-001"))
                .andExpect(jsonPath("$.data[0].cdr_location.evse_uid").value("CF-001-2"))
                .andExpect(jsonPath("$.data[0].cdr_location.connector_id").value("1"))
                .andExpect(jsonPath("$.data[0].currency").value("EUR"))
                .andExpect(jsonPath("$.data[0].total_energy").value(12.345))
                .andExpect(jsonPath("$.data[0].total_time").value(1.5))
                .andExpect(jsonPath("$.data[0].total_cost.excl_vat").value(5.94))
                .andExpect(jsonPath("$.data[0].charging_periods[0].dimensions[0].type").value("ENERGY"))
                .andExpect(jsonPath("$.data[0].last_updated").value("2026-03-01T11:30:05Z"));
    }

    @Test
    void cdrsAreFilteredOnLastUpdatedFromInclusiveToExclusive() throws Exception {
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/cdrs")
                        .param("date_from", "2026-03-02T10:30:05Z").param("date_to", "2026-03-03T10:30:05Z"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Total-Count", "1"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("aaaaaaaa-0000-0000-0000-000000000002"));
    }

    @Test
    void aCdrWithoutAStationLocationIsLeftOutCountedAndLoggedAtWarn(CapturedOutput output) throws Exception {
        double before = skipped();
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/cdrs"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Total-Count", "3"))
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[*].id", not(org.hamcrest.Matchers.hasItem("aaaaaaaa-0000-0000-0000-000000000004"))));
        assertThat(skipped() - before).isEqualTo(1.0);
        assertThat(output.getOut()).containsPattern("WARN.*1 CDR\\(s\\).*no OCPI location.*CF-999");
    }

    @Test
    void theSkippedCounterIsExposedToPrometheus() throws Exception {
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/cdrs")).andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("ocpi_cdr_skipped_total")));
    }

    private double skipped() {
        var counter = meters.find("ocpi.cdr.skipped").counter();
        return counter == null ? 0 : counter.count();
    }

    // ---- paging and parameter errors -------------------------------------------------------------

    @Test
    void limitZeroNegativeOffsetAndBadValuesAreInvalidParameters() throws Exception {
        for (var params : new String[][] {{"limit", "0"}, {"limit", "-1"}, {"offset", "-1"}, {"limit", "abc"},
                {"date_from", "yesterday"}, {"date_to", "2026-13-01T00:00:00Z"}}) {
            mvc.perform(ocpi("/ocpi/cpo/2.2.1/cdrs").param(params[0], params[1]))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status_code").value(2001))
                    .andExpect(jsonPath("$.data").doesNotExist())
                    .andExpect(jsonPath("$.timestamp", notNullValue()));
        }
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/locations").param("limit", "0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status_code").value(2001));
    }

    @Test
    void aLimitAboveTheMaximumIsCappedAsTheSpecificationSays() throws Exception {
        // OCPI 2.2.1 (transport and format, pagination): the server may return fewer objects than asked
        // for and reports its maximum in X-Limit. See ADR 0012.
        mvc.perform(ocpi("/ocpi/cpo/2.2.1/cdrs").param("limit", "101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status_code").value(1000))
                .andExpect(header().string("X-Limit", "100"))
                .andExpect(jsonPath("$.data.length()").value(3));
    }

    // ---- authentication --------------------------------------------------------------------------

    @Test
    void noTokenIs401WithTheOcpiEnvelope() throws Exception {
        for (String path : new String[] {"/ocpi/versions", "/ocpi/2.2.1", "/ocpi/cpo/2.2.1/locations", "/ocpi/cpo/2.2.1/cdrs"}) {
            mvc.perform(get(path))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("WWW-Authenticate", "Token"))
                    .andExpect(content().contentTypeCompatibleWith("application/json"))
                    .andExpect(jsonPath("$.status_code").value(2000))
                    .andExpect(jsonPath("$.status_message").value("Unauthorized"))
                    .andExpect(jsonPath("$.timestamp", notNullValue()));
        }
    }

    @Test
    void aWrongOrUnencodedTokenIs401() throws Exception {
        String wrong = Base64.getEncoder().encodeToString("wrong".getBytes(StandardCharsets.UTF_8));
        for (String authorization : new String[] {"Token " + wrong, "Token " + TOKEN, "Bearer " + TOKEN}) {
            mvc.perform(get("/ocpi/versions").header("Authorization", authorization))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.status_code").value(2000))
                    .andExpect(content().string(not(containsString(TOKEN))));
        }
    }

    @Test
    void theBase64TokenIsAccepted() throws Exception {
        mvc.perform(get("/ocpi/versions").header("Authorization", AUTH)).andExpect(status().isOk());
    }

    @Test
    void healthProbesAreOpen() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }
}
