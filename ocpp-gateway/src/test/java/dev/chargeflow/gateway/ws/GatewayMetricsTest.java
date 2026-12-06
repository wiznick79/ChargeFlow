package dev.chargeflow.gateway.ws;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final GatewayMetrics metrics = new GatewayMetrics(registry, new ConnectionRegistry());

    private double count(String action) {
        var counter = registry.find("chargeflow.gateway.messages").tags("action", action, "outcome", "error").counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void supportedActionsAndUnparsedFramesKeepTheirOwnTag() {
        metrics.message("Heartbeat", "error");
        metrics.message(GatewayMetrics.UNPARSED_ACTION, "error");

        assertThat(count("Heartbeat")).isEqualTo(1);
        assertThat(count("unparsed")).isEqualTo(1);
    }

    @Test
    void madeUpActionsShareOneTagInsteadOfCreatingASeriesEach() {
        for (int i = 0; i < 100; i++) {
            metrics.message("Random" + i, "error");
        }

        assertThat(count(GatewayMetrics.OTHER_ACTION)).isEqualTo(100);
        assertThat(registry.find("chargeflow.gateway.messages").counters()).hasSize(1);
    }
}
