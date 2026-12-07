package dev.chargeflow.session;

import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.event.StationHeartbeat;
import dev.chargeflow.common.json.ChargeFlowJson;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A W3C traceparent header on a Kafka record must continue as a span exported by the consumer side. */
@SpringBootTest(properties = {
        "management.tracing.sampling.probability=1.0",
        "management.tracing.opentelemetry.export.schedule-delay=100ms"})
@AutoConfigureMetrics
@AutoConfigureTracing // @SpringBootTest otherwise switches tracing off
@Import(TracePropagationIT.InMemoryExporterConfig.class)
@Testcontainers
class TracePropagationIT {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&currentSchema=session");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class InMemoryExporterConfig {
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @Autowired
    InMemorySpanExporter spans;

    @Test
    void traceparentOnKafkaRecordContinuesAsConsumerSpan() throws Exception {
        StationHeartbeat heartbeat = new StationHeartbeat(
                UUID.randomUUID(), "CP-TRACE-1", Instant.parse("2026-03-01T10:00:00Z"), Instant.now(),
                StationEvent.CURRENT_VERSION);
        ProducerRecord<String, String> record = new ProducerRecord<>(Topics.STATION_EVENTS,
                heartbeat.stationId(), ChargeFlowJson.mapper().writeValueAsString(heartbeat));
        record.headers().add("traceparent", TRACEPARENT.getBytes(StandardCharsets.UTF_8));

        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
            producer.send(record).get();
        }

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(spans.getFinishedSpanItems())
                        .as("exported spans: %s", spans.getFinishedSpanItems().stream()
                                .map(s -> s.getName() + "/" + s.getKind() + "/" + s.getTraceId() + "/parent=" + s.getParentSpanContext() + "/" + s.getAttributes()).toList())
                        .extracting(SpanData::getTraceId)
                        .contains(TRACE_ID));
    }
}
