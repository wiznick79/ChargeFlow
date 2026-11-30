package dev.chargeflow.session.config;

import dev.chargeflow.common.Topics;
import dev.chargeflow.session.CardSync;
import dev.chargeflow.session.domain.PoisonEventException;
import dev.chargeflow.session.live.LiveStationState;
import dev.chargeflow.session.messaging.KafkaSessionCompletedPublisher;
import dev.chargeflow.session.messaging.SessionCompletedPublisher;
import dev.chargeflow.session.messaging.StationEventListener;
import dev.chargeflow.session.persistence.ProcessedEventRepository;
import dev.chargeflow.session.persistence.SessionRepository;
import dev.chargeflow.session.processing.EventLatency;
import dev.chargeflow.session.processing.StationEventProcessor;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties(SessionProperties.class)
public class SessionConfig {

    // ---- topics (created on startup if missing; docker-compose creates them too) ----------------

    @Bean
    NewTopic stationEventsTopic() {
        return TopicBuilder.name(Topics.STATION_EVENTS).partitions(Topics.STATION_EVENTS_PARTITIONS).build();
    }

    @Bean
    NewTopic stationEventsDltTopic() {
        return TopicBuilder.name(Topics.dlt(Topics.STATION_EVENTS)).partitions(1).build();
    }

    @Bean
    NewTopic sessionCompletedTopic() {
        return TopicBuilder.name(Topics.SESSION_COMPLETED).partitions(Topics.STATION_EVENTS_PARTITIONS).build();
    }

    // ---- error handling: retry transient failures, dead-letter the rest ------------------------

    /**
     * Failures are retried with backoff (0.5s, 1s, 2s, ... up to 6 retries) so a short database or
     * Kafka outage heals itself. A {@link PoisonEventException} is never retried. When retries are
     * exhausted the record goes to {@code <topic>.dlt} (with the exception in headers) so one bad
     * message cannot block its partition. Letting the DLT choose the partition (-1) matters because
     * the DLT has fewer partitions than the source topic.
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
    SessionRepository sessionRepository(JdbcClient jdbc) {
        return new SessionRepository(jdbc);
    }

    @Bean
    ProcessedEventRepository processedEventRepository(JdbcClient jdbc) {
        return new ProcessedEventRepository(jdbc);
    }

    @Bean
    LiveStationState liveStationState(StringRedisTemplate redis, SessionProperties properties) {
        return new LiveStationState(redis, properties.onlineTtl());
    }

    @Bean
    SessionCompletedPublisher sessionCompletedPublisher(KafkaTemplate<String, String> kafka,
                                                        SessionProperties properties) {
        return new KafkaSessionCompletedPublisher(kafka, properties.kafkaSendTimeout());
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    EventLatency eventLatency(MeterRegistry metrics, Clock clock) {
        return new EventLatency(metrics, clock);
    }

    @Bean
    StationEventProcessor stationEventProcessor(TransactionTemplate tx, ProcessedEventRepository processed,
                                                SessionRepository sessions, SessionCompletedPublisher publisher,
                                                LiveStationState liveState, MeterRegistry metrics,
                                                EventLatency latency) {
        return new StationEventProcessor(tx, processed, sessions, publisher, liveState, metrics, latency);
    }

    @Bean
    StationEventListener stationEventListener(StationEventProcessor processor) {
        return new StationEventListener(processor);
    }

    @Bean
    CardSync cardSync(JdbcClient jdbc, StringRedisTemplate redis) {
        return new CardSync(jdbc, redis);
    }
}
