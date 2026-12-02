package dev.chargeflow.billing.config;

import dev.chargeflow.billing.messaging.KafkaOutboxPublisher;
import dev.chargeflow.billing.messaging.OutboxPublisher;
import dev.chargeflow.billing.messaging.OutboxRelay;
import dev.chargeflow.billing.messaging.RetentionJob;
import dev.chargeflow.billing.messaging.SessionCompletedListener;
import dev.chargeflow.billing.persistence.CdrRepository;
import dev.chargeflow.billing.persistence.OutboxRepository;
import dev.chargeflow.billing.persistence.TariffRepository;
import dev.chargeflow.billing.processing.BillingService;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties(BillingProperties.class)
public class BillingConfig {

    // ---- topics (created on startup if missing; docker-compose creates them too) ----------------

    @Bean
    NewTopic sessionCompletedTopic() {
        return TopicBuilder.name(Topics.SESSION_COMPLETED).partitions(Topics.STATION_EVENTS_PARTITIONS).build();
    }

    @Bean
    NewTopic sessionCompletedDltTopic() {
        return TopicBuilder.name(Topics.dlt(Topics.SESSION_COMPLETED)).partitions(1).build();
    }

    @Bean
    NewTopic cdrCreatedTopic() {
        return TopicBuilder.name(Topics.CDR_CREATED).partitions(Topics.STATION_EVENTS_PARTITIONS).build();
    }

    // ---- error handling: wait out outages, dead-letter what cannot succeed ----------------------

    /**
     * Same policy as session-service: outages (database, Kafka) pause the consumer and retry until
     * they heal; other failures are retried for {@code chargeflow.billing.retry.max-elapsed} and then
     * go to {@code session.completed.dlt}; a {@link dev.chargeflow.billing.domain.PoisonEventException}
     * (such as a missing tariff) goes there at once. See {@link ConsumerErrorHandling} and ADR 0008.
     */
    @Bean
    DefaultErrorHandler errorHandler(KafkaTemplate<String, String> template, BillingProperties properties) {
        return ConsumerErrorHandling.create(template, properties.retry().maxElapsed());
    }

    // ---- application beans ---------------------------------------------------------------------

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    TariffRepository tariffRepository(JdbcClient jdbc) {
        return new TariffRepository(jdbc);
    }

    @Bean
    CdrRepository cdrRepository(JdbcClient jdbc) {
        return new CdrRepository(jdbc);
    }

    @Bean
    OutboxRepository outboxRepository(JdbcClient jdbc) {
        return new OutboxRepository(jdbc);
    }

    @Bean
    BillingService billingService(TransactionTemplate tx, TariffRepository tariffs, CdrRepository cdrs,
                                  OutboxRepository outbox, Clock clock, MeterRegistry metrics) {
        return new BillingService(tx, tariffs, cdrs, outbox, clock, metrics);
    }

    @Bean
    SessionCompletedListener sessionCompletedListener(BillingService billing) {
        return new SessionCompletedListener(billing);
    }

    @Bean
    OutboxPublisher outboxPublisher(KafkaTemplate<String, String> kafka, BillingProperties properties) {
        return new KafkaOutboxPublisher(kafka, properties.kafkaSendTimeout());
    }

    @Bean
    OutboxRelay outboxRelay(TransactionTemplate tx, OutboxRepository outbox, OutboxPublisher publisher,
                            MeterRegistry metrics, BillingProperties properties) {
        return new OutboxRelay(tx, outbox, publisher, metrics, properties.outbox().batchSize());
    }

    @Bean
    RetentionJob retentionJob(OutboxRepository outbox, BillingProperties properties, MeterRegistry metrics) {
        return new RetentionJob(outbox, properties.retention().outbox(), properties.retention().batchSize(),
                properties.retention().maxBatchesPerRun(), metrics);
    }
}
