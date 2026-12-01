package dev.chargeflow.api;

import dev.chargeflow.web.auth.TokenAuthProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The API with token authentication switched on: only the actuator is open, docs included are not. */
@Testcontainers
@SpringBootTest(properties = {
        "spring.flyway.enabled=false",
        "chargeflow.auth.enabled=true"})
@AutoConfigureMockMvc
@AutoConfigureObservability
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ApiAuthIT {

    static final String READ_TOKEN = "it-read-token";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&readOnlyMode=always");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        // only the hash of the token is configured; one source, because a list binds from a single source
        registry.add("chargeflow.auth.tokens[0].name", () -> "reader");
        registry.add("chargeflow.auth.tokens[0].roles", () -> "read");
        registry.add("chargeflow.auth.tokens[0].sha256", () -> TokenAuthProperties.sha256Hex(READ_TOKEN));
    }

    @Autowired
    MockMvc mvc;

    @org.junit.jupiter.api.BeforeAll
    static void anomalySchema() {
        // /api/anomalies reads the table anomaly-service owns; an empty one is enough here
        var admin = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        org.flywaydb.core.Flyway.configure().dataSource(admin).schemas("anomaly").defaultSchema("anomaly")
                .createSchemas(true).locations("filesystem:../anomaly-service/src/main/resources/db/migration")
                .load().migrate();
    }

    @Test
    void anomaliesNeedATokenToo() throws Exception {
        mvc.perform(get("/api/anomalies"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        mvc.perform(get("/api/anomalies").header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isOk());
    }

    @Test
    void apiRequiresAToken() throws Exception {
        mvc.perform(get("/api/stations"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        mvc.perform(get("/api/stations").header("Authorization", "Bearer wrong"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aReadTokenGetsTheApi() throws Exception {
        mvc.perform(get("/api/stations").header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isOk());
    }

    @Test
    void aReadTokenCannotWrite() throws Exception {
        mvc.perform(post("/api/stations").header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    @Test
    void healthProbesAreOpen() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
    }

    @Test
    void swaggerAndApiDocsAreBehindTheToken() throws Exception {
        mvc.perform(get("/swagger-ui.html")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v3/api-docs").header("Authorization", "Bearer " + READ_TOKEN)).andExpect(status().isOk());
    }

    @Test
    void theStaticDashboardIsBehindTheTokenToo() throws Exception {
        mvc.perform(get("/index.html")).andExpect(status().isUnauthorized());
    }
}
