package dev.chargeflow.billing.config;

import dev.chargeflow.billing.messaging.OutboxRelay;
import dev.chargeflow.billing.messaging.RetentionJob;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class OutboxSchedulingConfigTest {

    @Test
    void theRegistrarUsesTheDedicatedSchedulerForBothTasks() {
        ThreadPoolTaskScheduler scheduler = OutboxSchedulingConfig.billingTaskScheduler();
        OutboxSchedulingConfig config = new OutboxSchedulingConfig(
                new BillingProperties(Duration.ofSeconds(5),
                        new BillingProperties.Outbox(Duration.ofMillis(500), 50),
                        new BillingProperties.Retry(Duration.ofSeconds(32)),
                        new BillingProperties.Retention(Duration.ofDays(7), 5000, Duration.ofHours(1), 100)), mock(OutboxRelay.class), mock(RetentionJob.class),
                scheduler);
        ScheduledTaskRegistrar registrar = new ScheduledTaskRegistrar();

        config.configureTasks(registrar);

        assertThat(registrar.getScheduler()).isSameAs(scheduler);
        assertThat(registrar.getFixedDelayTaskList()).hasSize(2);
        assertThat(registrar.getFixedDelayTaskList().get(1).getIntervalDuration())
                .isEqualTo(Duration.ofHours(1));
    }

    @Test
    void aBlockedTaskDoesNotStopAnotherOneFromRunning() throws Exception {
        ThreadPoolTaskScheduler scheduler = OutboxSchedulingConfig.billingTaskScheduler();
        scheduler.initialize();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch otherRan = new CountDownLatch(1);
        AtomicReference<String> otherThread = new AtomicReference<>();
        try {
            scheduler.schedule(() -> await(release), java.time.Instant.now());
            scheduler.schedule(() -> {
                otherThread.set(Thread.currentThread().getName());
                otherRan.countDown();
            }, java.time.Instant.now());

            assertThat(otherRan.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(otherThread.get()).startsWith("billing-sched-");
        } finally {
            release.countDown();
            scheduler.shutdown();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
