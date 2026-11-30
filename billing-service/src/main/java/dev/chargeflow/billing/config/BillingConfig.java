package dev.chargeflow.billing.config;

import dev.chargeflow.billing.domain.PoisonEventException;
import dev.chargeflow.billing.messaging.KafkaOutboxPublisher;
import dev.chargeflow.billing.messaging.OutboxPublisher;
import dev.chargeflow.billing.messaging.OutboxRelay;
import dev.chargeflow.billing.messaging.SessionCompletedListener;
import dev.chargeflow.billing.persistence.CdrRepository;
import dev.chargeflow.billing.persistence.OutboxRepository;
import dev.chargeflow.billing.persistence.TariffRepository;
import dev.chargeflow.billing.processing.BillingService;
import dev.chargeflow.common.Topics;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.ExponentialBackOff;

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

    // ---- error handling: retry transient failures, dead-letter the rest ------------------------

    /**
     * Same policy as session-service: exponential backoff (about 30 s) for transient failures,
     * no retry for {@link PoisonEventException}, then {@code session.completed.dlt}. The partition
     * is left to the producer because the DLT has fewer partitions than the source topic.
     */
    @Bean
    DefaultErrorHandler errorHandler(KafkaTemplate<String, String> template) {
        var recoverer = new DeadLetterPublishingRecoverer((KafkaOperations<?, ?>) template,
                (record, ex) -> new TopicPartition(Topics.dlt(record.topic()), -1));
        var backOff = new ExponentialBackOff(500L, 2.0);
        backOff.setMaxElapsedTime(32_000L);
        var handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(PoisonEventException.class);
        return handler;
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
}
