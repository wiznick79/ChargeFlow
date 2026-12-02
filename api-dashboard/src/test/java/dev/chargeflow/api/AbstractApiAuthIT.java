package dev.chargeflow.api;

import dev.chargeflow.web.auth.TokenAuthProperties;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Shared containers and token setup for the integration tests that run the API with authentication on. */
@Testcontainers
abstract class AbstractApiAuthIT {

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

    @BeforeAll
    static void anomalySchema() {
        // /api/anomalies reads the table anomaly-service owns; an empty one is enough here
        var admin = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(admin).schemas("anomaly").defaultSchema("anomaly")
                .createSchemas(true).locations("filesystem:../anomaly-service/src/main/resources/db/migration")
                .load().migrate();
    }
}
