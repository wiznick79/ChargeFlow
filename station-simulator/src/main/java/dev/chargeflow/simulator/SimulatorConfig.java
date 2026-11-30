package dev.chargeflow.simulator;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties(SimulatorProperties.class)
public class SimulatorConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConditionalOnProperty(prefix = "chargeflow.simulator", name = "enabled", havingValue = "true", matchIfMissing = true)
    SimulatorRunner simulatorRunner(SimulatorProperties props, Clock clock) {
        return new SimulatorRunner(props, clock);
    }
}
