package dev.chargeflow.session.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.chargeflow.common.Topics;
import dev.chargeflow.common.event.SessionCompleted;
import dev.chargeflow.common.json.ChargeFlowJson;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Keyed by sessionId; waits for the ack so a failure aborts the surrounding DB transaction. */
public class KafkaSessionCompletedPublisher implements SessionCompletedPublisher {

    private final KafkaTemplate<String, String> kafka;
    private final Duration timeout;

    public KafkaSessionCompletedPublisher(KafkaTemplate<String, String> kafka, Duration timeout) {
        this.kafka = kafka;
        this.timeout = timeout;
    }

    @Override
    public void publish(SessionCompleted event) {
        try {
            String json = ChargeFlowJson.mapper().writeValueAsString(event);
            kafka.send(Topics.SESSION_COMPLETED, event.sessionId().toString(), json)
                    .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize SessionCompleted", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing SessionCompleted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Could not publish SessionCompleted for " + event.sessionId(), e);
        }
    }
}
