package dev.chargeflow.ocpi;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The {@code db/dev} seed gives every demo station (CF-001..CF-003) and the smoke station CF-004 a location row. */
@Testcontainers
class DevSeedLocationsIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void devSeedHasALocationForEveryDemoAndSmokeStation() {
        var ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(ds).schemas("ocpi").defaultSchema("ocpi").createSchemas(true)
                .locations("filesystem:src/main/resources/db/migration", "filesystem:src/main/resources/db/dev")
                .load().migrate();

        List<String> ids = new JdbcTemplate(ds)
                .queryForList("SELECT station_id FROM ocpi.station_location ORDER BY station_id", String.class);

        assertThat(ids).containsExactly("CF-001", "CF-002", "CF-003", "CF-004");
    }
}
