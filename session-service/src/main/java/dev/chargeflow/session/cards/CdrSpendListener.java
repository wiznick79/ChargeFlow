package dev.chargeflow.session.cards;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.ChargeDetailRecord;
import dev.chargeflow.common.json.ChargeFlowJson;
import dev.chargeflow.session.domain.PoisonEventException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

/**
 * Consumes {@code billing.cdr-created} in its own consumer group, through the same listener container
 * factory (and so the same failure policy and platform threads) as the station-event listener.
 * Unparsable records go straight to {@code billing.cdr-created.dlt}; a CDR for an unknown session is
 * retried for the bounded window and then dead-lettered.
 */
public class CdrSpendListener {

    private final CardLimits limits;

    public CdrSpendListener(CardLimits limits) {
        this.limits = limits;
    }

    @KafkaListener(topics = Topics.CDR_CREATED, groupId = Topics.GROUP_SESSION_SERVICE_SPEND)
    public void onRecord(ConsumerRecord<String, String> record) {
        limits.applyCdr(parse(record));
    }

    static ChargeDetailRecord parse(ConsumerRecord<String, String> record) {
        try {
            ChargeDetailRecord cdr = ChargeFlowJson.mapper().readValue(record.value(), ChargeDetailRecord.class);
            if (cdr == null || cdr.id() == null || cdr.sessionId() == null || cdr.amount() == null
                    || cdr.currency() == null || cdr.createdAt() == null) {
                throw new PoisonEventException("CDR is missing mandatory fields");
            }
            if (cdr.amount().signum() < 0) {
                throw new PoisonEventException("CDR " + cdr.id() + " has a negative amount");
            }
            return cdr;
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new PoisonEventException("Cannot parse record at " + record.topic() + "-" + record.partition()
                    + "@" + record.offset() + ": " + e.getMessage(), e);
        }
    }
}
