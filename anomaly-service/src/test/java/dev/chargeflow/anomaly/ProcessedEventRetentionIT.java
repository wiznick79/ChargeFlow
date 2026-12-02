package dev.chargeflow.anomaly;

import dev.chargeflow.anomaly.persistence.ProcessedEventRetention;
import dev.chargeflow.anomaly.persistence.RetentionJob;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.function.IntConsumer;

import static org.assertj.core.api.Assertions.assertThat;

/** The processed_event retention against a real Postgres. */
@Testcontainers
class ProcessedEventRetentionIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static JdbcClient jdbc;
    static ProcessedEventRetention retention;

    @BeforeAll
    static void start() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("anomaly").defaultSchema("anomaly").createSchemas(true)
                .ignoreMigrationPatterns("*:missing")
                .locations("classpath:db/migration")
                .load().migrate();
        jdbc = JdbcClient.create(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl() + "&currentSchema=anomaly", POSTGRES.getUsername(), POSTGRES.getPassword()));
        retention = new ProcessedEventRetention(jdbc);
    }

    @BeforeEach
    void clean() {
        jdbc.sql("DELETE FROM processed_event").update();
    }

    private static void event(int daysAgo, int count) {
        for (int i = 0; i < count; i++) {
            jdbc.sql("INSERT INTO processed_event (event_id, processed_at)"
                            + " VALUES (:id, now() - make_interval(days => :days))")
                    .param("id", UUID.randomUUID()).param("days", daysAgo).update();
        }
    }

    private static int delete(Duration age, int batchSize) {
        return retention.deleteOlderThan(age, batchSize, 1000, n -> { });
    }

    private static long count() {
        return jdbc.sql("SELECT count(*) FROM processed_event").query(Long.class).single();
    }

    @Test
    void deletesOldRowsInSeveralBatchesAndKeepsTheRest() {
        event(15, 5);
        event(13, 1);
        event(0, 1);

        int deleted = delete(Duration.ofDays(14), 2);

        assertThat(deleted).isEqualTo(5);
        assertThat(count()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM processed_event WHERE processed_at < now() - interval '14 days'")
                .query(Long.class).single()).isZero();
    }

    @Test
    void anExactMultipleOfTheBatchSizeStillTerminates() {
        event(15, 4);

        assertThat(delete(Duration.ofDays(14), 2)).isEqualTo(4);
        assertThat(count()).isZero();
    }

    @Test
    void zeroAgeIsANoOp() {
        event(15, 3);

        assertThat(delete(Duration.ZERO, 2)).isZero();
        assertThat(count()).isEqualTo(3);
    }

    @Test
    void twoConcurrentRunsDeleteEachRowOnceAndFailNeither() throws Exception {
        event(15, 600);
        event(0, 3);
        CyclicBarrier start = new CyclicBarrier(2);

        CompletableFuture<Integer> a = CompletableFuture.supplyAsync(() -> run(start));
        CompletableFuture<Integer> b = CompletableFuture.supplyAsync(() -> run(start));

        assertThat(a.get() + b.get()).isEqualTo(600);
        assertThat(count()).isEqualTo(3);
    }

    private static int run(CyclicBarrier start) {
        try {
            start.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return delete(Duration.ofDays(14), 5);
    }

    @Test
    void theJobCountsDeletedRows() {
        event(15, 3);
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();

        RetentionJob job = new RetentionJob(retention, Duration.ofDays(14), 2, 100, metrics);
        assertThat(metrics.find("chargeflow.retention.failures").counter()).isNotNull();
        assertThat(metrics.find("chargeflow.retention.deleted").tag("table", "processed_event").counter()).isNotNull();
        job.run();

        assertThat(metrics.counter("chargeflow.retention.deleted", "table", "processed_event").count())
                .isEqualTo(3.0);
        assertThat(metrics.counter("chargeflow.retention.failures").count()).isZero();
    }

    @Test
    void theJobSwallowsARepositoryExceptionAndCountsTheFailure() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        ProcessedEventRetention failing = new ProcessedEventRetention(jdbc) {
            @Override
            public int deleteOlderThan(Duration age, int batchSize, int maxBatches, IntConsumer onBatch) {
                throw new IllegalStateException("database down");
            }
        };

        new RetentionJob(failing, Duration.ofDays(14), 2, 100, metrics).run();

        assertThat(metrics.counter("chargeflow.retention.failures").count()).isEqualTo(1.0);
    }

    @Test
    void theJobDoesNothingWhenDisabled() {
        event(15, 3);
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();

        new RetentionJob(retention, Duration.ZERO, 2, 100, metrics).run();

        assertThat(count()).isEqualTo(3);
        assertThat(metrics.counter("chargeflow.retention.deleted", "table", "processed_event").count()).isZero();
    }

    @Test
    void aRunDeletesAtMostMaxBatchesAndTheNextRunContinues() {
        event(15, 30);
        event(0, 4);

        assertThat(retention.deleteOlderThan(Duration.ofDays(14), 5, 2, n -> { })).isEqualTo(10);
        assertThat(count()).isEqualTo(24);
        assertThat(retention.deleteOlderThan(Duration.ofDays(14), 5, 2, n -> { })).isEqualTo(10);
        assertThat(count()).isEqualTo(14);
    }

    @Test
    void rowsDeletedBeforeALaterBatchFailsAreStillCounted() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        ProcessedEventRetention failing = new ProcessedEventRetention(jdbc) {
            @Override
            public int deleteOlderThan(Duration age, int batchSize, int maxBatches, IntConsumer onBatch) {
                onBatch.accept(5);
                throw new IllegalStateException("second batch failed");
            }
        };

        new RetentionJob(failing, Duration.ofDays(14), 5, 100, metrics).run();

        assertThat(metrics.counter("chargeflow.retention.deleted", "table", "processed_event").count()).isEqualTo(5.0);
        assertThat(metrics.counter("chargeflow.retention.failures").count()).isEqualTo(1.0);
    }
}
