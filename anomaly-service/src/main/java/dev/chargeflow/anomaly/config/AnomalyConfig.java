package dev.chargeflow.anomaly.config;

import dev.chargeflow.anomaly.domain.AnomalyRule;
import dev.chargeflow.anomaly.domain.IdleZeroEnergy;
import dev.chargeflow.anomaly.domain.ImplausiblePower;
import dev.chargeflow.anomaly.domain.OverlappingCardUse;
import dev.chargeflow.anomaly.explain.ExplanationDispatcher;
import dev.chargeflow.anomaly.messaging.SessionCompletedListener;
import dev.chargeflow.anomaly.persistence.AnomalyRepository;
import dev.chargeflow.anomaly.persistence.ProcessedEventRetention;
import dev.chargeflow.anomaly.persistence.RetentionJob;
import dev.chargeflow.anomaly.persistence.SeenSessionRepository;
import dev.chargeflow.anomaly.processing.AnomalyService;
import dev.chargeflow.common.Topics;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

@Configuration
@EnableScheduling   // RetentionJob, via AnomalySchedulingConfig
@EnableConfigurationProperties(AnomalyProperties.class)
public class AnomalyConfig {

    // ---- topics (created on startup if missing; docker-compose and the infra chart create them too) --

    @Bean
    NewTopic sessionCompletedTopic() {
        return TopicBuilder.name(Topics.SESSION_COMPLETED).partitions(Topics.STATION_EVENTS_PARTITIONS).build();
    }

    @Bean
    NewTopic sessionCompletedDltTopic() {
        return TopicBuilder.name(Topics.dlt(Topics.SESSION_COMPLETED)).partitions(1).build();
    }

    // ---- error handling ----------------------------------------------------------------------------

    /**
     * Outages pause the consumer and retry until they heal; other failures are retried for
     * {@code chargeflow.anomaly.retry.max-elapsed} and then go to {@code session.completed.dlt}; a
     * {@link dev.chargeflow.anomaly.domain.PoisonEventException} goes there at once (ADR 0008).
     */
    @Bean
    DefaultErrorHandler errorHandler(KafkaTemplate<String, String> template, AnomalyProperties properties) {
        return ConsumerErrorHandling.create(template, properties.retry().maxElapsed());
    }

    // ---- application beans -------------------------------------------------------------------------

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    List<AnomalyRule> anomalyRules(AnomalyProperties properties) {
        return List.of(
                new ImplausiblePower(properties.maxPowerKw(), properties.minChargingSeconds()),
                new OverlappingCardUse(),
                new IdleZeroEnergy(Duration.ofMinutes(properties.idleZeroEnergyMinutes())));
    }

    @Bean
    SeenSessionRepository seenSessionRepository(JdbcClient jdbc, AnomalyProperties properties) {
        return new SeenSessionRepository(jdbc, properties.overlapLookback());
    }

    @Bean
    AnomalyRepository anomalyRepository(JdbcClient jdbc) {
        return new AnomalyRepository(jdbc);
    }

    @Bean
    ProcessedEventRetention processedEventRetention(JdbcClient jdbc) {
        return new ProcessedEventRetention(jdbc);
    }

    @Bean
    RetentionJob retentionJob(ProcessedEventRetention retention, AnomalyProperties properties, MeterRegistry metrics) {
        return new RetentionJob(retention, properties.retention().processedEvent(),
                properties.retention().batchSize(), properties.retention().maxBatchesPerRun(), metrics);
    }

    @Bean
    AnomalyService anomalyService(TransactionTemplate tx, SeenSessionRepository seen, AnomalyRepository anomalies,
                                  List<AnomalyRule> rules, Clock clock, MeterRegistry metrics,
                                  ExplanationDispatcher explanations) {
        return new AnomalyService(tx, seen, anomalies, rules, clock, metrics, explanations);
    }

    @Bean
    SessionCompletedListener sessionCompletedListener(AnomalyService anomalies) {
        return new SessionCompletedListener(anomalies);
    }
}
