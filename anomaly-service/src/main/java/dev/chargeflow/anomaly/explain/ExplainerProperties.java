package dev.chargeflow.anomaly.explain;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * {@code chargeflow.anomaly.explainer.*} (ADR 0014). Off by default.
 *
 * @param maxConcurrent most explainer calls in flight at once; the rest wait up to {@code timeout}, then are dropped
 * @param apiKey bound from the environment variable {@code ANTHROPIC_API_KEY}; never logged
 */
@ConfigurationProperties("chargeflow.anomaly.explainer")
public record ExplainerProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("https://api.anthropic.com") String baseUrl,
        @DefaultValue("") String apiKey,
        @DefaultValue("claude-haiku-5-5") String model,
        @DefaultValue("10s") Duration timeout,
        @DefaultValue("4") int maxConcurrent) {

    public ExplainerProperties {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("chargeflow.anomaly.explainer.timeout must be positive");
        }
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("chargeflow.anomaly.explainer.max-concurrent must be >= 1");
        }
        if (enabled && (apiKey == null || apiKey.isBlank())) {
            throw new IllegalArgumentException("chargeflow.anomaly.explainer.enabled is true but no API key is set: "
                    + "provide ANTHROPIC_API_KEY (chargeflow.anomaly.explainer.api-key), or disable the explainer");
        }
    }

    @Override
    public String toString() {
        return "ExplainerProperties[enabled=" + enabled + ", baseUrl=" + baseUrl + ", apiKey=****, model=" + model
                + ", timeout=" + timeout + ", maxConcurrent=" + maxConcurrent + "]";
    }
}
