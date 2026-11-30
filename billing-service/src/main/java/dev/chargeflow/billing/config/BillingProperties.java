package dev.chargeflow.billing.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("chargeflow.billing")
public record BillingProperties(
        @DefaultValue("5s") Duration kafkaSendTimeout,
        @DefaultValue Outbox outbox) {

    public record Outbox(
            @DefaultValue("500ms") Duration pollInterval,
            @DefaultValue("50") int batchSize) {
    }
}
