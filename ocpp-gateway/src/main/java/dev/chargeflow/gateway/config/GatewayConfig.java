package dev.chargeflow.gateway.config;

import dev.chargeflow.common.Topics;
import dev.chargeflow.gateway.kafka.EventPublisher;
import dev.chargeflow.gateway.kafka.KafkaEventPublisher;
import dev.chargeflow.gateway.ocpp.CardRegistry;
import dev.chargeflow.gateway.ocpp.OcppRequestHandler;
import dev.chargeflow.gateway.ocpp.StationSecretStore;
import dev.chargeflow.gateway.ocpp.TransactionIdGenerator;
import dev.chargeflow.gateway.redis.CardSeeder;
import dev.chargeflow.gateway.redis.DedupeStore;
import dev.chargeflow.gateway.redis.RedisCardRegistry;
import dev.chargeflow.gateway.redis.RedisStationSecretStore;
import dev.chargeflow.gateway.redis.RedisTransactionIdGenerator;
import dev.chargeflow.gateway.ws.ConnectionRegistry;
import dev.chargeflow.gateway.ws.GatewayMetrics;
import dev.chargeflow.gateway.ws.OcppWebSocketHandler;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayConfig {

    private final GatewayProperties properties;

    public GatewayConfig(GatewayProperties properties) {
        this.properties = properties;
    }

    /** Created on startup if missing (docker-compose creates it too). Keyed by stationId. */
    @Bean
    NewTopic stationEventsTopic() {
        return TopicBuilder.name(Topics.STATION_EVENTS).partitions(Topics.STATION_EVENTS_PARTITIONS).build();
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    CardRegistry cardRegistry(StringRedisTemplate redis) {
        return new RedisCardRegistry(redis);
    }

    @Bean
    StationSecretStore stationSecretStore(StringRedisTemplate redis) {
        return new RedisStationSecretStore(redis);
    }

    @Bean
    TransactionIdGenerator transactionIdGenerator(StringRedisTemplate redis, MeterRegistry meterRegistry) {
        return new RedisTransactionIdGenerator(redis, meterRegistry);
    }

    @Bean
    DedupeStore dedupeStore(StringRedisTemplate redis) {
        return new DedupeStore(redis, properties.dedupeTtl());
    }

    @Bean
    CardSeeder cardSeeder(StringRedisTemplate redis) {
        return new CardSeeder(redis, properties);
    }

    @Bean
    EventPublisher eventPublisher(KafkaTemplate<String, String> kafka) {
        return new KafkaEventPublisher(kafka, properties.kafkaSendTimeout());
    }

    @Bean
    OcppRequestHandler ocppRequestHandler(Clock clock, CardRegistry cards, TransactionIdGenerator ids) {
        return new OcppRequestHandler(clock, cards, ids, properties.heartbeatIntervalSeconds());
    }

    @Bean
    ConnectionRegistry connectionRegistry() {
        return new ConnectionRegistry();
    }

    @Bean
    GatewayMetrics gatewayMetrics(MeterRegistry meterRegistry, ConnectionRegistry connections) {
        return new GatewayMetrics(meterRegistry, connections);
    }

    @Bean
    OcppWebSocketHandler ocppWebSocketHandler(OcppRequestHandler requestHandler, EventPublisher publisher,
                                              DedupeStore dedupe, ConnectionRegistry connections,
                                              GatewayMetrics metrics) {
        return new OcppWebSocketHandler(requestHandler, publisher, dedupe, connections, metrics);
    }
}
