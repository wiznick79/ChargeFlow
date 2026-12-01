package dev.chargeflow.anomaly.domain;

import dev.chargeflow.common.event.SessionCompleted;

import java.time.Instant;
import java.util.UUID;

/**
 * What the rules know about one completed session. {@code idTag} and {@code chargingEndedAt} may be
 * null (a station can start without a card; events from before {@code chargingEndedAt} existed).
 */
public record SessionFact(
        UUID eventId,
        UUID sessionId,
        String stationId,
        String idTag,
        Instant startedAt,
        Instant stoppedAt,
        Instant chargingEndedAt,
        long energyWh) {

    public static SessionFact of(SessionCompleted event) {
        return new SessionFact(event.eventId(), event.sessionId(), event.stationId(), event.idTag(),
                event.startedAt(), event.stoppedAt(), event.chargingEndedAt(), event.energyWh());
    }

    /** When the energy reading last increased; the stop time when the event does not say. */
    public Instant chargingEnd() {
        return chargingEndedAt != null ? chargingEndedAt : stoppedAt;
    }
}
