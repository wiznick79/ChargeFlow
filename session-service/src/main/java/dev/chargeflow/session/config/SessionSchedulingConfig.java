package dev.chargeflow.session.config;

import dev.chargeflow.session.TransactionCounterSeeder;
import dev.chargeflow.session.persistence.RetentionJob;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Registers the counter seeder and the processed_event retention with their configured intervals. The seeder
 * runs at a fixed rate (an overlapping seed is harmless, the script only raises), retention at a fixed delay.
 * Retention is capped per run (see {@code chargeflow.session.retention.max-batches-per-run}), so even on a
 * shared scheduler thread it cannot hold the seeder back for long; with virtual threads enabled Boot's
 * scheduler runs every execution on its own thread anyway (see SessionSchedulingConfigTest).
 */
@Configuration
public class SessionSchedulingConfig implements SchedulingConfigurer {

    private final SessionProperties properties;
    private final TransactionCounterSeeder seeder;
    private final RetentionJob retention;

    public SessionSchedulingConfig(SessionProperties properties, TransactionCounterSeeder seeder,
                                   RetentionJob retention) {
        this.properties = properties;
        this.seeder = seeder;
        this.retention = retention;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedRateTask(seeder::seed, properties.counterSeedInterval());
        registrar.addFixedDelayTask(retention::run, properties.retention().interval());
    }
}
