package dev.chargeflow.billing.config;

import dev.chargeflow.billing.messaging.OutboxRelay;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/** Polls the outbox at a fixed delay (the next poll starts after the previous one has finished). */
@Configuration
@EnableScheduling
public class OutboxSchedulingConfig implements SchedulingConfigurer {

    private final BillingProperties properties;
    private final OutboxRelay relay;

    public OutboxSchedulingConfig(BillingProperties properties, OutboxRelay relay) {
        this.properties = properties;
        this.relay = relay;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(relay::publishPending, properties.outbox().pollInterval());
    }
}
