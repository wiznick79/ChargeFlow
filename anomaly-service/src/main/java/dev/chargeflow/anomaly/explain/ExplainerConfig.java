package dev.chargeflow.anomaly.explain;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;

/** Optional LLM explanations (ADR 0014): {@link NoopExplainer} and no threads unless enabled. */
@Configuration
@EnableConfigurationProperties(ExplainerProperties.class)
public class ExplainerConfig {

    @Bean
    AnomalyExplainer anomalyExplainer(ExplainerProperties properties, MeterRegistry metrics) {
        if (!properties.enabled()) {
            return new NoopExplainer();
        }
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.timeout()).build();
        return new ClaudeExplainer(client, properties, metrics);
    }

    @Bean(destroyMethod = "close")
    ExplanationDispatcher explanationDispatcher(ExplainerProperties properties, AnomalyExplainer explainer,
                                                ExplanationStore store, MeterRegistry metrics) {
        return properties.enabled()
                ? ExplanationDispatcher.virtualThreads(explainer, store, metrics, properties.maxConcurrent(),
                        properties.timeout())
                : ExplanationDispatcher.disabled();
    }
}
