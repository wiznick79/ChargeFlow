package dev.chargeflow.session.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("chargeflow.session")
public record SessionProperties(
        @DefaultValue("3m") Duration onlineTtl,
        @DefaultValue("5s") Duration kafkaSendTimeout,
        @DefaultValue("60s") Duration counterSeedInterval,
        @DefaultValue Retry retry) {

    /** @param maxElapsed how long a failure that is not transient is retried before it is dead-lettered */
    public record Retry(@DefaultValue("32s") Duration maxElapsed) {
    }
}
