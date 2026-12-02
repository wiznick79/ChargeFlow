package dev.chargeflow.billing.config;

import dev.chargeflow.billing.messaging.OutboxRelay;
import dev.chargeflow.billing.messaging.RetentionJob;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Polls the outbox at a fixed delay (the next poll starts after the previous one has finished) and runs
 * the retention job. They get separate threads so a long retention run can never delay the relay.
 */
@Configuration
@EnableScheduling
public class OutboxSchedulingConfig implements SchedulingConfigurer {

    private final BillingProperties properties;
    private final OutboxRelay relay;
    private final RetentionJob retention;
    private final ThreadPoolTaskScheduler scheduler;

    public OutboxSchedulingConfig(BillingProperties properties, OutboxRelay relay, RetentionJob retention,
                                  @Qualifier("billingTaskScheduler") ThreadPoolTaskScheduler scheduler) {
        this.properties = properties;
        this.relay = relay;
        this.retention = retention;
        this.scheduler = scheduler;
    }

    /** Two threads: one for the relay, one for retention. Static so it does not depend on this class. */
    @Bean(name = "billingTaskScheduler")
    static ThreadPoolTaskScheduler billingTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("billing-sched-");
        return scheduler;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.setTaskScheduler(scheduler);
        registrar.addFixedDelayTask(relay::publishPending, properties.outbox().pollInterval());
        registrar.addFixedDelayTask(retention::run, properties.retention().interval());
    }
}
