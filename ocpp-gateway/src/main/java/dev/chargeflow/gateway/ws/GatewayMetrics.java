package dev.chargeflow.gateway.ws;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Metrics: {@code chargeflow.gateway.stations.connected} (gauge),
 * {@code chargeflow.gateway.messages} (counter by action and outcome: ok | duplicate | error) and
 * {@code chargeflow.gateway.errors} (counter by OCPP error code).
 */
public class GatewayMetrics {

    private final MeterRegistry registry;

    public GatewayMetrics(MeterRegistry registry, ConnectionRegistry connections) {
        this.registry = registry;
        Gauge.builder("chargeflow.gateway.stations.connected", connections, ConnectionRegistry::size)
                .description("Stations with an open WebSocket connection")
                .register(registry);
    }

    public void message(String action, String outcome) {
        registry.counter("chargeflow.gateway.messages", "action", action, "outcome", outcome).increment();
    }

    public void error(String errorCode) {
        registry.counter("chargeflow.gateway.errors", "code", errorCode).increment();
    }
}
