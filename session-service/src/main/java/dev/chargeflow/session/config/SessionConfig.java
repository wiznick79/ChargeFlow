package dev.chargeflow.session.config;

import dev.chargeflow.common.Topics;
import dev.chargeflow.session.CardSync;
import dev.chargeflow.session.TransactionCounterSeeder;
import dev.chargeflow.session.cards.CardLimits;
import dev.chargeflow.session.cards.CardReconciler;
import dev.chargeflow.session.cards.CardRepository;
import dev.chargeflow.session.cards.CdrSpendListener;
import dev.chargeflow.session.cards.SpendRepository;
import dev.chargeflow.session.auth.DemoStationSeeder;
import dev.chargeflow.session.auth.StationCredentialService;
import dev.chargeflow.session.auth.StationCredentialSync;
import dev.chargeflow.session.live.LiveStationState;
import dev.chargeflow.session.messaging.KafkaSessionCompletedPublisher;
import dev.chargeflow.session.messaging.SessionCompletedPublisher;
import dev.chargeflow.session.messaging.StationEventListener;
import dev.chargeflow.session.persistence.ProcessedEventRepository;
import dev.chargeflow.session.persistence.ProcessedEventRetention;
import dev.chargeflow.session.persistence.RetentionJob;
import dev.chargeflow.session.persistence.SessionRepository;
import dev.chargeflow.session.processing.EventLatency;
import dev.chargeflow.session.processing.StationEventProcessor;
import dev.chargeflow.web.auth.TokenAuthConfig;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;

@Configuration
@EnableScheduling   // CardReconciler (cron); the seeder and RetentionJob via SessionSchedulingConfig
@Import(TokenAuthConfig.class)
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

    // Owned by billing-service; declared here too (same partitions) so the spend listener does not
    // depend on billing having started first. Creating an existing topic is a no-op.
    @Bean
    NewTopic cdrCreatedTopic() {
        return TopicBuilder.name(Topics.CDR_CREATED).partitions(Topics.STATION_EVENTS_PARTITIONS).build();
    }

    @Bean
    NewTopic cdrCreatedDltTopic() {
        return TopicBuilder.name(Topics.dlt(Topics.CDR_CREATED)).partitions(1).build();
    }

    // ---- error handling: wait out outages, dead-letter what cannot succeed ----------------------

    /**
     * Outages (database, Kafka) pause the consumer and retry until they heal; other failures are
     * retried for {@code chargeflow.session.retry.max-elapsed} and then go to {@code <topic>.dlt};
     * a {@link dev.chargeflow.session.domain.PoisonEventException} goes there at once. See
     * {@link ConsumerErrorHandling} and ADR 0008.
     */
    @Bean
    DefaultErrorHandler errorHandler(KafkaTemplate<String, String> template, SessionProperties properties) {
        return ConsumerErrorHandling.create(template, properties.retry().maxElapsed());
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
    ProcessedEventRetention processedEventRetention(JdbcClient jdbc) {
        return new ProcessedEventRetention(jdbc);
    }

    @Bean
    RetentionJob retentionJob(ProcessedEventRetention retention, SessionProperties properties, MeterRegistry metrics) {
        return new RetentionJob(retention, properties.retention().processedEvent(),
                properties.retention().batchSize(), properties.retention().maxBatchesPerRun(), metrics);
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
    CardSync cardSync(CardRepository cards, StringRedisTemplate redis) {
        return new CardSync(cards, redis);
    }

    // ---- cards and monthly spend limits (ADR 0011) ---------------------------------------------

    @Bean
    CardRepository cardRepository(JdbcClient jdbc) {
        return new CardRepository(jdbc);
    }

    @Bean
    SpendRepository spendRepository(JdbcClient jdbc) {
        return new SpendRepository(jdbc);
    }

    @Bean
    CardLimits cardLimits(TransactionTemplate tx, CardRepository cards, SpendRepository spend,
                          StringRedisTemplate redis, Clock clock) {
        return new CardLimits(tx, cards, spend, redis, clock);
    }

    @Bean
    CdrSpendListener cdrSpendListener(CardLimits limits) {
        return new CdrSpendListener(limits);
    }

    @Bean
    CardReconciler cardReconciler(CardRepository cards, CardLimits limits, CardSync cardSync) {
        return new CardReconciler(cards, limits, cardSync);
    }

    @Bean
    TransactionCounterSeeder transactionCounterSeeder(SessionRepository sessions, StringRedisTemplate redis,
                                                      SessionProperties properties) {
        return new TransactionCounterSeeder(sessions, redis, properties.counterSeedHeadroom());
    }

    @Bean
    StationCredentialService stationCredentialService(JdbcClient jdbc, StringRedisTemplate redis) {
        return new StationCredentialService(jdbc, redis);
    }

    @Bean
    StationCredentialSync stationCredentialSync(JdbcClient jdbc, StringRedisTemplate redis) {
        return new StationCredentialSync(jdbc, redis);
    }

    @Bean
    DemoStationSeeder demoStationSeeder(JdbcClient jdbc,
                                        @Value("${chargeflow.demo-stations.seed:}") String seed,
                                        @Value("${chargeflow.demo-stations.count:3}") int count) {
        return new DemoStationSeeder(jdbc, seed, count);
    }
}
