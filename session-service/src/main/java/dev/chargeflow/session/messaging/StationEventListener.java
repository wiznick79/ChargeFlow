package dev.chargeflow.session.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.json.ChargeFlowJson;
import dev.chargeflow.session.domain.PoisonEventException;
import dev.chargeflow.session.processing.StationEventProcessor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;

/**
 * Consumes {@code ocpp.station-events}. Unparsable records throw {@link PoisonEventException},
 * which the error handler sends to {@code ocpp.station-events.dlt} without retrying.
 */
public class StationEventListener {

    private static final Logger log = LoggerFactory.getLogger(StationEventListener.class);

    private final StationEventProcessor processor;

    public StationEventListener(StationEventProcessor processor) {
        this.processor = processor;
    }

    @KafkaListener(topics = Topics.STATION_EVENTS, groupId = Topics.GROUP_SESSION_SERVICE)
    public void onRecord(ConsumerRecord<String, String> record) {
        StationEvent event = parse(record);
        if (!event.stationId().equals(record.key())) {
            log.warn("Event {} has stationId {} but Kafka key {}", event.eventId(), event.stationId(), record.key());
        }
        processor.handle(event);
    }

    static StationEvent parse(ConsumerRecord<String, String> record) {
        try {
            StationEvent event = ChargeFlowJson.mapper().readValue(record.value(), StationEvent.class);
            if (event == null || event.eventId() == null || event.stationId() == null
                    || event.receivedAt() == null || event.occurredAt() == null) {
                throw new PoisonEventException("Event is missing mandatory fields");
            }
            return event;
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new PoisonEventException("Cannot parse record at " + record.topic() + "-" + record.partition()
                    + "@" + record.offset() + ": " + e.getMessage(), e);
        }
    }
}
