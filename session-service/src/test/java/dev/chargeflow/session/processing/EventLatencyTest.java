package dev.chargeflow.session.processing;

import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.event.StationHeartbeat;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class EventLatencyTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final String NAME = "chargeflow.session.event.latency";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final EventLatency latency = new EventLatency(registry, Clock.fixed(NOW, ZoneOffset.UTC));

    private static StationEvent receivedAt(Instant receivedAt) {
        return new StationHeartbeat(UUID.randomUUID(), "CF-1", NOW, receivedAt, StationEvent.CURRENT_VERSION);
    }

    private static long bucketCount(Timer timer, double seconds) {
        for (var bucket : timer.takeSnapshot().histogramCounts()) {
            if (bucket.bucket(TimeUnit.SECONDS) == seconds) {
                return (long) bucket.count();
            }
        }
        throw new AssertionError("no bucket at " + seconds + "s");
    }

    @Test
    void recordsNowMinusReceivedAt() {
        latency.record(receivedAt(NOW.minusMillis(1500)));

        Timer timer = registry.find(NAME).timer();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(1500.0);
        assertThat(bucketCount(timer, 2.0)).isEqualTo(1);
        assertThat(bucketCount(timer, 1.0)).isEqualTo(0);
    }

    @Test
    void negativeLatencyFromSkewedClockIsRecordedAsZero() {
        latency.record(receivedAt(NOW.plusSeconds(3)));

        Timer timer = registry.find(NAME).timer();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.NANOSECONDS)).isZero();
    }

    @Test
    void timerHasNoTags() {
        latency.record(receivedAt(NOW));

        assertThat(registry.find(NAME).timer().getId().getTags()).isEmpty();
    }
}
