package dev.chargeflow.session.processing;

import dev.chargeflow.common.event.StationEvent;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Clock;
import java.time.Duration;

/**
 * The event-to-session latency SLI: time from the gateway receiving an event ({@code receivedAt})
 * to session-service having committed it. Untagged on purpose (cardinality guard); the SLO buckets
 * are what the dashboards and alerts query.
 */
public class EventLatency {

    static final String NAME = "chargeflow.session.event.latency";

    private final Timer timer;
    private final Clock clock;

    public EventLatency(MeterRegistry registry, Clock clock) {
        this.clock = clock;
        this.timer = Timer.builder(NAME)
                .description("Time from gateway receipt of a station event to its commit in session-service")
                .serviceLevelObjectives(Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500),
                        Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5))
                .register(registry);
    }

    public void record(StationEvent event) {
        Duration latency = Duration.between(event.receivedAt(), clock.instant());
        timer.record(latency.isNegative() ? Duration.ZERO : latency);
    }
}
