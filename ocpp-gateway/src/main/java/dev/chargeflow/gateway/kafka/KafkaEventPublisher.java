package dev.chargeflow.gateway.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends events as JSON strings, keyed by stationId so one station's events stay ordered on one
 * partition. Waits for the broker ack (producer is configured with acks=all + idempotence): the
 * station only gets its reply once the event is safely stored.
 */
public class KafkaEventPublisher implements EventPublisher {

    private static final ObjectMapper MAPPER = ChargeFlowJson.mapper();

    private final KafkaTemplate<String, String> kafka;
    private final Duration timeout;

    public KafkaEventPublisher(KafkaTemplate<String, String> kafka, Duration timeout) {
        this.kafka = kafka;
        this.timeout = timeout;
    }

    @Override
    public void publish(StationEvent event) {
        String json;
        try {
            json = MAPPER.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new EventPublishException("Cannot serialize " + event.getClass().getSimpleName(), e);
        }
        var record = new ProducerRecord<>(Topics.STATION_EVENTS, event.stationId(), json);
        record.headers().add("eventType", event.getClass().getSimpleName().getBytes(StandardCharsets.UTF_8));
        try {
            kafka.send(record).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EventPublishException("Interrupted while publishing", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new EventPublishException("Kafka publish failed for station " + event.stationId(), e);
        }
    }
}
