package dev.chargeflow.session.config;

import dev.chargeflow.session.TransactionCounterSeeder;
import dev.chargeflow.session.persistence.RetentionJob;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class SessionSchedulingConfigTest {

    @Test
    void registersTheSeederAtAFixedRateAndRetentionAtAFixedDelayWithTheConfiguredIntervals() {
        SessionProperties properties = new SessionProperties(Duration.ofMinutes(3), Duration.ofSeconds(5),
                Duration.ofSeconds(45), 100_000, new SessionProperties.Retry(Duration.ofSeconds(32)),
                new SessionProperties.Retention(Duration.ofDays(14), 5000, Duration.ofMinutes(30), 100));
        ScheduledTaskRegistrar registrar = new ScheduledTaskRegistrar();

        new SessionSchedulingConfig(properties, mock(TransactionCounterSeeder.class), mock(RetentionJob.class))
                .configureTasks(registrar);

        assertThat(registrar.getFixedRateTaskList()).singleElement()
                .satisfies(t -> assertThat(t.getIntervalDuration()).isEqualTo(Duration.ofSeconds(45)));
        assertThat(registrar.getFixedDelayTaskList()).singleElement()
                .satisfies(t -> assertThat(t.getIntervalDuration()).isEqualTo(Duration.ofMinutes(30)));
    }

    /**
     * With {@code spring.threads.virtual.enabled=true} Boot configures a SimpleAsyncTaskScheduler, which runs
     * every task execution on its own thread. A scheduled task that is stuck (a long retention run) therefore
     * cannot hold back another one (the seeder tick).
     */
    @Test
    void aBlockedScheduledTaskDoesNotDelayAnother() throws Exception {
        SimpleAsyncTaskScheduler scheduler = new SimpleAsyncTaskScheduler();
        scheduler.setVirtualThreads(true);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch blockedStarted = new CountDownLatch(1);
        CountDownLatch seederRan = new CountDownLatch(1);
        try {
            scheduler.scheduleWithFixedDelay(() -> {
                blockedStarted.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, Duration.ofHours(1));
            assertThat(blockedStarted.await(5, TimeUnit.SECONDS)).isTrue();

            scheduler.scheduleAtFixedRate(seederRan::countDown, Duration.ofMillis(50));

            assertThat(seederRan.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            scheduler.close();
        }
    }
}
