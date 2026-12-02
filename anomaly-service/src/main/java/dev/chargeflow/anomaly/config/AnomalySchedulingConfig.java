package dev.chargeflow.anomaly.config;

import dev.chargeflow.anomaly.persistence.RetentionJob;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/** Registers the processed_event retention with its configured interval (fixed delay). */
@Configuration
public class AnomalySchedulingConfig implements SchedulingConfigurer {

    private final AnomalyProperties properties;
    private final RetentionJob retention;

    public AnomalySchedulingConfig(AnomalyProperties properties, RetentionJob retention) {
        this.properties = properties;
        this.retention = retention;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(retention::run, properties.retention().interval());
    }
}
