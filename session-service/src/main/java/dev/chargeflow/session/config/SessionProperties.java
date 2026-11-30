package dev.chargeflow.session.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("chargeflow.session")
public record SessionProperties(
        @DefaultValue("3m") Duration onlineTtl,
        @DefaultValue("5s") Duration kafkaSendTimeout) {
}
