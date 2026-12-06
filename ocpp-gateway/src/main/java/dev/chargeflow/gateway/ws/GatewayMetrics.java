package dev.chargeflow.gateway.ws;

import dev.chargeflow.gateway.ocpp.OcppRequestHandler;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Metrics: {@code chargeflow.gateway.stations.connected} (gauge),
 * {@code chargeflow.gateway.messages} (counter by action and outcome: ok | duplicate | error) and
 * {@code chargeflow.gateway.errors} (counter by OCPP error code).
 *
 * <p>The action tag comes from the station, so any action the gateway does not support is counted as
 * {@value #OTHER_ACTION}: otherwise a station sending made-up action names would create a new time series
 * for each one.
 */
public class GatewayMetrics {

    static final String OTHER_ACTION = "other";
    /** The action tag of a frame that could not be parsed at all. */
    static final String UNPARSED_ACTION = "unparsed";

    private final MeterRegistry registry;

    public GatewayMetrics(MeterRegistry registry, ConnectionRegistry connections) {
        this.registry = registry;
        Gauge.builder("chargeflow.gateway.stations.connected", connections, ConnectionRegistry::size)
                .description("Stations with an open WebSocket connection")
                .register(registry);
    }

    public void message(String action, String outcome) {
        String tag = OcppRequestHandler.SUPPORTED_ACTIONS.contains(action) || UNPARSED_ACTION.equals(action)
                ? action : OTHER_ACTION;
        registry.counter("chargeflow.gateway.messages", "action", tag, "outcome", outcome).increment();
    }

    public void error(String errorCode) {
        registry.counter("chargeflow.gateway.errors", "code", errorCode).increment();
    }
}
