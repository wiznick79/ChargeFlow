package dev.chargeflow.session;

import dev.chargeflow.common.RedisKeys;
import dev.chargeflow.session.persistence.SessionRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The seeder against a real Postgres and Redis: the counter is raised to the highest stored id plus the headroom, never lowered. */
@Testcontainers
class TransactionCounterSeederIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static StringRedisTemplate redis;
    static JdbcClient jdbc;
    static final long HEADROOM = 100_000;
    static TransactionCounterSeeder seeder;
    static LettuceConnectionFactory connectionFactory;

    @BeforeAll
    static void start() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("session").defaultSchema("session").createSchemas(true)
                .ignoreMigrationPatterns("*:missing")
                .locations("classpath:db/migration")
                .load().migrate();
        jdbc = JdbcClient.create(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl() + "&currentSchema=session", POSTGRES.getUsername(), POSTGRES.getPassword()));
        connectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
        redis.afterPropertiesSet();
        seeder = new TransactionCounterSeeder(new SessionRepository(jdbc), redis, HEADROOM);
    }

    @AfterAll
    static void stop() {
        connectionFactory.destroy();
    }

    @BeforeEach
    void clean() {
        jdbc.sql("DELETE FROM charging_session").update();
        redis.delete(RedisKeys.TRANSACTION_ID);
    }

    private static void session(String station, long transactionId) {
        jdbc.sql("INSERT INTO charging_session (id, station_id, transaction_id, status)"
                        + " VALUES (:id, :station, :tx, 'ACTIVE')")
                .param("id", UUID.randomUUID()).param("station", station).param("tx", transactionId).update();
    }

    @Test
    void emptyTableAndNoKeySeedsZeroSoTheNextIdIsOne() {
        seeder.seed();

        assertThat(redis.opsForValue().get(RedisKeys.TRANSACTION_ID)).isEqualTo("0");
        assertThat(redis.opsForValue().increment(RedisKeys.TRANSACTION_ID)).isEqualTo(1L);
    }

    @Test
    void sessionsAndNoKeySeedsTheHighestTransactionIdPlusHeadroom() {
        session("CP-1", 12);
        session("CP-2", 57);
        session("CP-1", 30);

        seeder.seed();

        assertThat(redis.opsForValue().get(RedisKeys.TRANSACTION_ID)).isEqualTo("100057");
    }

    @Test
    void aHigherCounterIsLeftAlone() {
        session("CP-1", 57);
        redis.opsForValue().set(RedisKeys.TRANSACTION_ID, "90");

        seeder.seed();

        assertThat(redis.opsForValue().get(RedisKeys.TRANSACTION_ID)).isEqualTo("90");
    }

    @Test
    void aLowerCounterIsRaisedToTheMaximumPlusHeadroom() {
        session("CP-1", 57);
        redis.opsForValue().set(RedisKeys.TRANSACTION_ID, "10");

        seeder.seed();

        assertThat(redis.opsForValue().get(RedisKeys.TRANSACTION_ID)).isEqualTo("100057");
    }

    @Test
    void aCounterBetweenTheMaximumAndTheMaximumPlusHeadroomDoesNotJumpOnEveryTick() {
        session("CP-1", 57);
        redis.opsForValue().set(RedisKeys.TRANSACTION_ID, "100");

        seeder.seed();
        seeder.seed();

        assertThat(redis.opsForValue().get(RedisKeys.TRANSACTION_ID)).isEqualTo("100");
    }

    @Test
    void aSeededCounterIsNotRaisedAgainByTheNextTick() {
        session("CP-1", 57);

        seeder.seed();
        redis.opsForValue().increment(RedisKeys.TRANSACTION_ID);
        seeder.seed();

        assertThat(redis.opsForValue().get(RedisKeys.TRANSACTION_ID)).isEqualTo("100058");
    }

    @Test
    void zeroHeadroomBehavesLikeTheOldScript() {
        session("CP-1", 57);

        new TransactionCounterSeeder(new SessionRepository(jdbc), redis, 0).seed();

        assertThat(redis.opsForValue().get(RedisKeys.TRANSACTION_ID)).isEqualTo("57");
    }
}
