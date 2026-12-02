package dev.chargeflow.billing;

import dev.chargeflow.billing.messaging.RetentionJob;
import dev.chargeflow.billing.persistence.OutboxRepository;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.function.IntConsumer;

import static org.assertj.core.api.Assertions.assertThat;

/** The published-outbox retention against a real Postgres. Unpublished rows must never be touched. */
@Testcontainers
class OutboxRetentionIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static JdbcClient jdbc;
    static OutboxRepository outbox;

    @BeforeAll
    static void start() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("billing").defaultSchema("billing").createSchemas(true)
                .ignoreMigrationPatterns("*:missing")
                .locations("classpath:db/migration")
                .load().migrate();
        jdbc = JdbcClient.create(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl() + "&currentSchema=billing", POSTGRES.getUsername(), POSTGRES.getPassword()));
        outbox = new OutboxRepository(jdbc);
    }

    @BeforeEach
    void clean() {
        jdbc.sql("DELETE FROM outbox").update();
    }

    /** {@code publishedDaysAgo < 0} inserts an unpublished row created {@code createdDaysAgo} days ago. */
    private static void rows(int count, int createdDaysAgo, int publishedDaysAgo) {
        jdbc.sql("INSERT INTO outbox (topic, msg_key, payload, created_at, published_at)"
                        + " SELECT 't', 'k', 'p', now() - make_interval(days => :created),"
                        + " CASE WHEN :published < 0 THEN NULL ELSE now() - make_interval(days => :published) END"
                        + " FROM generate_series(1, :count)")
                .param("created", createdDaysAgo).param("published", publishedDaysAgo).param("count", count)
                .update();
    }

    private static int delete(Duration age, int batchSize) {
        return outbox.deletePublishedBefore(age, batchSize, 1000, n -> { });
    }

    private static long count() {
        return jdbc.sql("SELECT count(*) FROM outbox").query(Long.class).single();
    }

    private static long unpublished() {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single();
    }

    @Test
    void deletesOnlyOldPublishedRowsInSeveralBatches() {
        rows(5, 9, 8);     // published 8 days ago: go
        rows(2, 7, 6);     // published 6 days ago: stay
        rows(3, 30, -1);   // unpublished and old: stay
        rows(2, 0, -1);    // unpublished and new: stay

        int deleted = delete(Duration.ofDays(7), 2);

        assertThat(deleted).isEqualTo(5);
        assertThat(count()).isEqualTo(7);
        assertThat(unpublished()).isEqualTo(5);
    }

    @Test
    void anExactMultipleOfTheBatchSizeStillTerminates() {
        rows(4, 9, 8);

        assertThat(delete(Duration.ofDays(7), 2)).isEqualTo(4);
        assertThat(count()).isZero();
    }

    @Test
    void zeroAgeIsANoOp() {
        rows(3, 9, 8);

        assertThat(delete(Duration.ZERO, 2)).isZero();
        assertThat(count()).isEqualTo(3);
    }

    @Test
    void twoConcurrentRunsDeleteEachRowOnceAndLeaveUnpublishedRowsAlone() throws Exception {
        rows(600, 9, 8);
        rows(20, 30, -1);
        rows(10, 0, 0);    // published just now: stays
        CyclicBarrier start = new CyclicBarrier(2);

        CompletableFuture<Integer> a = CompletableFuture.supplyAsync(() -> run(start));
        CompletableFuture<Integer> b = CompletableFuture.supplyAsync(() -> run(start));

        assertThat(a.get() + b.get()).isEqualTo(600);
        assertThat(count()).isEqualTo(30);
        assertThat(unpublished()).isEqualTo(20);
    }

    private static int run(CyclicBarrier start) {
        try {
            start.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return delete(Duration.ofDays(7), 5);
    }

    @Test
    void theJobCountsDeletedRowsAndRegistersTheFailureCounterAtZero() {
        rows(3, 9, 8);
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();

        RetentionJob job = new RetentionJob(outbox, Duration.ofDays(7), 2, 100, metrics);
        assertThat(metrics.find("chargeflow.retention.failures").counter()).isNotNull();
        job.run();

        assertThat(metrics.counter("chargeflow.retention.deleted", "table", "outbox").count()).isEqualTo(3.0);
        assertThat(metrics.counter("chargeflow.retention.failures").count()).isZero();
    }

    @Test
    void theJobSwallowsARepositoryExceptionAndCountsTheFailure() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        OutboxRepository failing = new OutboxRepository(jdbc) {
            @Override
            public int deletePublishedBefore(Duration age, int batchSize, int maxBatches, IntConsumer onBatch) {
                throw new IllegalStateException("database down");
            }
        };

        new RetentionJob(failing, Duration.ofDays(7), 2, 100, metrics).run();

        assertThat(metrics.counter("chargeflow.retention.failures").count()).isEqualTo(1.0);
    }

    @Test
    void theJobDoesNothingWhenDisabled() {
        rows(3, 9, 8);
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();

        new RetentionJob(outbox, Duration.ZERO, 2, 100, metrics).run();

        assertThat(count()).isEqualTo(3);
        assertThat(metrics.counter("chargeflow.retention.deleted", "table", "outbox").count()).isZero();
    }

    @Test
    void aRunDeletesAtMostMaxBatchesAndTheNextRunContinues() {
        rows(30, 9, 8);
        rows(4, 30, -1);

        assertThat(outbox.deletePublishedBefore(Duration.ofDays(7), 5, 2, n -> { })).isEqualTo(10);
        assertThat(count()).isEqualTo(24);
        assertThat(outbox.deletePublishedBefore(Duration.ofDays(7), 5, 2, n -> { })).isEqualTo(10);
        assertThat(count()).isEqualTo(14);
        assertThat(unpublished()).isEqualTo(4);
    }

    @Test
    void rowsDeletedBeforeALaterBatchFailsAreStillCounted() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        OutboxRepository failing = new OutboxRepository(jdbc) {
            @Override
            public int deletePublishedBefore(Duration age, int batchSize, int maxBatches, IntConsumer onBatch) {
                onBatch.accept(5);
                throw new IllegalStateException("second batch failed");
            }
        };

        new RetentionJob(failing, Duration.ofDays(7), 5, 100, metrics).run();

        assertThat(metrics.counter("chargeflow.retention.deleted", "table", "outbox").count()).isEqualTo(5.0);
        assertThat(metrics.counter("chargeflow.retention.failures").count()).isEqualTo(1.0);
    }
}
