package dev.chargeflow.billing.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("chargeflow.billing")
public record BillingProperties(
        @DefaultValue("5s") Duration kafkaSendTimeout,
        @DefaultValue Outbox outbox,
        @DefaultValue Retry retry) {

    public record Outbox(
            @DefaultValue("500ms") Duration pollInterval,
            @DefaultValue("50") int batchSize) {
    }

    /** @param maxElapsed how long a failure that is not transient is retried before it is dead-lettered */
    public record Retry(@DefaultValue("32s") Duration maxElapsed) {
    }
}
