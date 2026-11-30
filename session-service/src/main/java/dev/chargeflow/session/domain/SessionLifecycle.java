package dev.chargeflow.session.domain;

import dev.chargeflow.common.event.MeterValuesReceived;
import dev.chargeflow.common.event.TransactionStarted;
import dev.chargeflow.common.event.TransactionStopped;
import dev.chargeflow.session.domain.ChargingSession.Status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

/**
 * The session state machine, as pure functions (no I/O) so every case is unit-testable.
 *
 * <pre>
 *                 start                 stop
 *   (none) ───────────────▶ ACTIVE ───────────────▶ COMPLETED
 *     │                                                  ▲
 *     │ stop (start never seen)        start arrives     │
 *     └──────────────▶ INCOMPLETE ───────────────────────┘
 * </pre>
 *
 * Anything that does not fit (duplicates, stale readings, unknown transactions) is
 * {@link Transition.Kind#IGNORED} with a note; only self-contradicting data throws
 * {@link PoisonEventException}.
 */
public final class SessionLifecycle {

    public static Transition onStarted(Optional<ChargingSession> existing, TransactionStarted event, UUID newId) {
        if (existing.isEmpty()) {
            return Transition.created(new ChargingSession(newId, event.stationId(), event.transactionId(),
                    event.connectorId(), event.idTag(), Status.ACTIVE, micros(event.occurredAt()), null,
                    event.meterStartWh(), null, 0L, null), null);
        }
        ChargingSession session = existing.get();
        if (session.status() == Status.INCOMPLETE) {
            long energy = energy(event.meterStartWh(), session.meterStopWh(), session);
            return Transition.completed(new ChargingSession(session.id(), session.stationId(),
                    session.transactionId(), event.connectorId(), event.idTag(), Status.COMPLETED,
                    micros(event.occurredAt()), session.stoppedAt(), event.meterStartWh(), session.meterStopWh(),
                    energy, session.lastEnergyAt()));
        }
        return Transition.ignored(session, "TransactionStarted for a session that is already " + session.status());
    }

    public static Transition onMeterValues(Optional<ChargingSession> existing, MeterValuesReceived event) {
        if (event.transactionId() == null) {
            return Transition.ignored(null, "MeterValues without transactionId");
        }
        if (existing.isEmpty()) {
            return Transition.ignored(null, "MeterValues for unknown transaction " + event.transactionId());
        }
        ChargingSession session = existing.get();
        if (session.status() != Status.ACTIVE) {
            return Transition.ignored(session, "MeterValues for a session that is " + session.status());
        }
        long energySoFar = event.energyWh() - session.meterStartWh();
        if (energySoFar < 0) {
            return Transition.ignored(session, "MeterValues below the start reading");
        }
        if (energySoFar < session.energyWh()) {
            return Transition.ignored(session, "Stale MeterValues (older reading than already recorded)");
        }
        // Idle time starts when the energy stops increasing, so only an increase moves lastEnergyAt.
        var lastEnergyAt = energySoFar > session.energyWh() ? micros(event.occurredAt()) : session.lastEnergyAt();
        return Transition.updated(new ChargingSession(session.id(), session.stationId(), session.transactionId(),
                session.connectorId(), session.idTag(), session.status(), session.startedAt(), session.stoppedAt(),
                session.meterStartWh(), session.meterStopWh(), energySoFar, lastEnergyAt));
    }

    public static Transition onStopped(Optional<ChargingSession> existing, TransactionStopped event, UUID newId) {
        if (existing.isEmpty()) {
            return Transition.created(new ChargingSession(newId, event.stationId(), event.transactionId(), null,
                    event.idTag(), Status.INCOMPLETE, null, micros(event.occurredAt()), null, event.meterStopWh(),
                    null, null), "TransactionStopped without a known start; waiting for it");
        }
        ChargingSession session = existing.get();
        if (session.status() != Status.ACTIVE) {
            return Transition.ignored(session, "TransactionStopped for a session that is already " + session.status());
        }
        long energy = energy(session.meterStartWh(), event.meterStopWh(), session);
        // The stop reading is authoritative; if it is higher than the last meter reading, energy was
        // still flowing until then.
        var lastEnergyAt = energy > session.energyWh() ? micros(event.occurredAt()) : session.lastEnergyAt();
        return Transition.completed(new ChargingSession(session.id(), session.stationId(), session.transactionId(),
                session.connectorId(), session.idTag(), Status.COMPLETED, session.startedAt(),
                micros(event.occurredAt()), session.meterStartWh(), event.meterStopWh(), energy, lastEnergyAt));
    }

    /**
     * Postgres stores microseconds. Every instant that enters a session is cut to that precision
     * here, so the value held in memory is identical to the one read back from the database.
     * Otherwise a stop time that never touched the database (nanoseconds) compared with a stored
     * "last energy" time (rounded to microseconds) could shift an idle duration across a minute
     * boundary.
     */
    private static Instant micros(Instant instant) {
        return instant.truncatedTo(ChronoUnit.MICROS);
    }

    private static long energy(long meterStartWh, long meterStopWh, ChargingSession session) {
        if (meterStopWh < meterStartWh) {
            throw new PoisonEventException("Transaction %d on %s: meterStop %d is below meterStart %d"
                    .formatted(session.transactionId(), session.stationId(), meterStopWh, meterStartWh));
        }
        return meterStopWh - meterStartWh;
    }

    private SessionLifecycle() {
    }
}
