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
        @DefaultValue List<String> seedCards) {
}
