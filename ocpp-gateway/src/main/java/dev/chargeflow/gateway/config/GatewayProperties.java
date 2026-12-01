package dev.chargeflow.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

@ConfigurationProperties("chargeflow.gateway")
public record GatewayProperties(
        @DefaultValue("CF-[0-9]{3,}") String stationIdPattern,
        @DefaultValue("60") int heartbeatIntervalSeconds,
        @DefaultValue("10m") Duration dedupeTtl,
        @DefaultValue("5s") Duration kafkaSendTimeout,
        @DefaultValue List<String> seedCards,
        @DefaultValue StationAuth stationAuth) {

    /** @param enabled require HTTP Basic credentials (OCPP security profile 1) on the WebSocket handshake */
    public record StationAuth(@DefaultValue("false") boolean enabled) {
    }
}
