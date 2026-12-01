package dev.chargeflow.session.processing;

import dev.chargeflow.common.event.MeterValuesReceived;
import dev.chargeflow.common.event.SessionCompleted;
import dev.chargeflow.common.event.StationBooted;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.event.StationHeartbeat;
import dev.chargeflow.common.event.StationStatusChanged;
import dev.chargeflow.common.event.TransactionStarted;
import dev.chargeflow.common.event.TransactionStopped;
import dev.chargeflow.session.domain.ChargingSession;
import dev.chargeflow.session.domain.SessionLifecycle;
import dev.chargeflow.session.domain.Transition;
import dev.chargeflow.session.live.LiveStationState;
import dev.chargeflow.session.messaging.SessionCompletedPublisher;
import dev.chargeflow.session.persistence.ProcessedEventRepository;
import dev.chargeflow.session.persistence.SessionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Applies one station event, exactly once in effect.
 *
 * <p>In ONE database transaction: record the event id in {@code processed_event} (a duplicate id
 * stops here), apply the session transition, and — when a session completes — publish
 * {@code session.completed} and wait for the broker ack. If anything fails the whole transaction
 * rolls back and the Kafka error handler retries, so the marker is never committed without its
 * effects. A crash after the publish but before the commit re-publishes the same SessionCompleted
 * (same deterministic eventId) on retry; billing deduplicates.
 *
 * <p>The Redis live state is updated after the commit; it is a cache, so a failure there is logged
 * and does not fail the event.
 */
public class StationEventProcessor {

    private static final Logger log = LoggerFactory.getLogger(StationEventProcessor.class);

    private record Result(boolean duplicate, ChargingSession session) {
    }

    private final TransactionTemplate tx;
    private final ProcessedEventRepository processed;
    private final SessionRepository sessions;
    private final SessionCompletedPublisher publisher;
    private final LiveStationState liveState;
    private final MeterRegistry metrics;
    private final EventLatency latency;

    public StationEventProcessor(TransactionTemplate tx, ProcessedEventRepository processed,
                                 SessionRepository sessions, SessionCompletedPublisher publisher,
                                 LiveStationState liveState, MeterRegistry metrics,
                                 EventLatency latency) {
        this.tx = tx;
        this.processed = processed;
        this.sessions = sessions;
        this.publisher = publisher;
        this.liveState = liveState;
        this.metrics = metrics;
        this.latency = latency;
    }

    public void handle(StationEvent event) {
        Result result = tx.execute(status -> applyInTransaction(event));

        if (result.duplicate()) {
            log.debug("Skipping already processed event {} ({})", event.eventId(), type(event));
            count(event, "duplicate");
            return;
        }
        count(event, "applied");
        latency.record(event);
        try {
            liveState.apply(event, result.session());
        } catch (RuntimeException e) {
            log.warn("Live state update failed for {} {}: {}", event.stationId(), type(event), e.toString());
        }
    }

    private Result applyInTransaction(StationEvent event) {
        if (!processed.markProcessed(event.eventId())) {
            return new Result(true, null);
        }
        ChargingSession session = switch (event) {
            case TransactionStarted e -> transition(e.stationId(), e.transactionId(), e,
                    existing -> SessionLifecycle.onStarted(existing, e, UUID.randomUUID()));
            case MeterValuesReceived e -> e.transactionId() == null
                    ? transition(e, SessionLifecycle.onMeterValues(Optional.empty(), e))
                    : transition(e.stationId(), e.transactionId(), e,
                    existing -> SessionLifecycle.onMeterValues(existing, e));
            case TransactionStopped e -> transition(e.stationId(), e.transactionId(), e,
                    existing -> SessionLifecycle.onStopped(existing, e, UUID.randomUUID()));
            case StationBooted e -> null;
            case StationHeartbeat e -> null;
            case StationStatusChanged e -> null;
        };
        return new Result(false, session);
    }

    private ChargingSession transition(String stationId, long transactionId, StationEvent event,
                                       Function<Optional<ChargingSession>, Transition> step) {
        Optional<ChargingSession> existing = sessions.findForUpdate(stationId, transactionId);
        return transition(event, step.apply(existing));
    }

    private ChargingSession transition(StationEvent event, Transition t) {
        switch (t.kind()) {
            case CREATED -> {
                sessions.insert(t.session());
                if (t.note() != null) {
                    log.warn("{} {}: {}", event.stationId(), type(event), t.note());
                }
            }
            case UPDATED -> sessions.update(t.session());
            case COMPLETED -> {
                sessions.update(t.session());
                publisher.publish(toSessionCompleted(t.session()));
                log.info("Session {} on {} completed: {} Wh", t.session().id(), t.session().stationId(),
                        t.session().energyWh());
            }
            case IGNORED -> {
                log.warn("{} {} ignored: {}", event.stationId(), type(event), t.note());
                count(event, "ignored");
            }
        }
        return t.session();
    }

    static SessionCompleted toSessionCompleted(ChargingSession s) {
        // Deterministic id: re-publishing after a retry yields an identical event.
        UUID eventId = UUID.nameUUIDFromBytes(("session-completed:" + s.id()).getBytes(StandardCharsets.UTF_8));
        // Without any energy increase there is no known end of charging, hence no idle time.
        Instant chargingEndedAt = s.lastEnergyAt() != null && !s.lastEnergyAt().isAfter(s.stoppedAt())
                ? s.lastEnergyAt() : s.stoppedAt();
        return new SessionCompleted(eventId, s.id(), s.stationId(), s.connectorId(), s.idTag(), s.startedAt(),
                s.stoppedAt(), chargingEndedAt, s.energyWh(), SessionCompleted.CURRENT_VERSION);
    }

    private void count(StationEvent event, String outcome) {
        metrics.counter("chargeflow.session.events", "type", type(event), "outcome", outcome).increment();
    }

    private static String type(StationEvent event) {
        return event.getClass().getSimpleName();
    }
}
