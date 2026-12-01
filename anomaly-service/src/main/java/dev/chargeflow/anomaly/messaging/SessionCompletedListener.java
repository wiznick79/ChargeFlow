package dev.chargeflow.anomaly.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.chargeflow.anomaly.domain.PoisonEventException;
import dev.chargeflow.anomaly.processing.AnomalyService;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.SessionCompleted;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

/** Consumes {@code session.completed}; unparsable records are dead-lettered without retries. */
public class SessionCompletedListener {

    private final AnomalyService anomalies;

    public SessionCompletedListener(AnomalyService anomalies) {
        this.anomalies = anomalies;
    }

    @KafkaListener(topics = Topics.SESSION_COMPLETED, groupId = Topics.GROUP_ANOMALY_SERVICE)
    public void onRecord(ConsumerRecord<String, String> record) {
        anomalies.inspect(parse(record));
    }

    static SessionCompleted parse(ConsumerRecord<String, String> record) {
        try {
            SessionCompleted event = ChargeFlowJson.mapper().readValue(record.value(), SessionCompleted.class);
            if (event == null) {
                throw new PoisonEventException("Empty SessionCompleted record");
            }
            return event;
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new PoisonEventException("Cannot parse record at " + record.topic() + "-" + record.partition()
                    + "@" + record.offset() + ": " + e.getMessage(), e);
        }
    }
}
