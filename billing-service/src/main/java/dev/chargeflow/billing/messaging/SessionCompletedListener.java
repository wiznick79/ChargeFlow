package dev.chargeflow.billing.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.chargeflow.billing.domain.PoisonEventException;
import dev.chargeflow.billing.processing.BillingService;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.SessionCompleted;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

/** Consumes {@code session.completed}; unparsable records are dead-lettered without retries. */
public class SessionCompletedListener {

    private final BillingService billing;

    public SessionCompletedListener(BillingService billing) {
        this.billing = billing;
    }

    @KafkaListener(topics = Topics.SESSION_COMPLETED, groupId = Topics.GROUP_BILLING_SERVICE)
    public void onRecord(ConsumerRecord<String, String> record) {
        billing.bill(parse(record));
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
