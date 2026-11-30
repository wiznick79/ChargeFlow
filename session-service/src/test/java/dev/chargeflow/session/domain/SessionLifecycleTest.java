package dev.chargeflow.session.domain;

import dev.chargeflow.common.event.MeterValuesReceived;
import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.common.event.TransactionStarted;
import dev.chargeflow.common.event.TransactionStopped;
import dev.chargeflow.session.domain.ChargingSession.Status;
import dev.chargeflow.session.domain.Transition.Kind;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionLifecycleTest {

    private static final Instant T0 = Instant.parse("2026-03-01T10:00:00Z");
    private static final Instant T1 = T0.plusSeconds(1800);
    private static final UUID NEW_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static TransactionStarted started(long meterStart) {
        return new TransactionStarted(UUID.randomUUID(), "CF-001", T0, T0, StationEvent.CURRENT_VERSION,
                42, 1, "CARD-1", meterStart);
    }

    private static MeterValuesReceived meter(Long txId, long energy) {
        return new MeterValuesReceived(UUID.randomUUID(), "CF-001", T0.plusSeconds(60), T0, StationEvent.CURRENT_VERSION,
                1, txId, energy, 7000);
    }

    private static TransactionStopped stopped(long meterStop) {
        return new TransactionStopped(UUID.randomUUID(), "CF-001", T1, T1, StationEvent.CURRENT_VERSION,
                42, "CARD-1", meterStop, "Local");
    }

    private static ChargingSession active(long meterStart, long energy) {
        return new ChargingSession(NEW_ID, "CF-001", 42, 1, "CARD-1", Status.ACTIVE, T0, null, meterStart, null,
                energy, null);
    }

    @Test
    void timestampsAreCutToMicrosecondsSoTheyMatchWhatPostgresStores() {
        Instant withNanos = Instant.parse("2026-03-01T10:00:00.123456789Z");
        Instant micros = Instant.parse("2026-03-01T10:00:00.123456Z");

        var started = SessionLifecycle.onStarted(Optional.empty(),
                new TransactionStarted(UUID.randomUUID(), "CF-001", withNanos, T0, StationEvent.CURRENT_VERSION,
                        42, 1, "CARD-1", 1000), NEW_ID).session();
        var metered = SessionLifecycle.onMeterValues(Optional.of(active(1000, 0)),
                new MeterValuesReceived(UUID.randomUUID(), "CF-001", withNanos, T0, StationEvent.CURRENT_VERSION,
                        1, 42L, 1600, 7000)).session();
        var stopped = SessionLifecycle.onStopped(Optional.of(active(1000, 0)),
                new TransactionStopped(UUID.randomUUID(), "CF-001", withNanos, T0, StationEvent.CURRENT_VERSION,
                        42, "CARD-1", 2000, "Local"), NEW_ID).session();

        assertThat(started.startedAt()).isEqualTo(micros);
        assertThat(metered.lastEnergyAt()).isEqualTo(micros);
        assertThat(stopped.stoppedAt()).isEqualTo(micros);
        assertThat(stopped.lastEnergyAt()).isEqualTo(micros);
    }

    @Test
    void lastEnergyAtMovesOnlyWhenEnergyIncreases() {
        Instant first = T0.plusSeconds(60);
        var afterFirst = SessionLifecycle.onMeterValues(Optional.of(active(1000, 0)),
                new MeterValuesReceived(UUID.randomUUID(), "CF-001", first, T0, StationEvent.CURRENT_VERSION,
                        1, 42L, 1600, 7000)).session();
        assertThat(afterFirst.lastEnergyAt()).isEqualTo(first);

        // same reading again, later: the car is full, energy no longer increases
        var afterPlateau = SessionLifecycle.onMeterValues(Optional.of(afterFirst),
                new MeterValuesReceived(UUID.randomUUID(), "CF-001", first.plusSeconds(600), T0,
                        StationEvent.CURRENT_VERSION, 1, 42L, 1600, 0)).session();
        assertThat(afterPlateau.lastEnergyAt()).isEqualTo(first);
        assertThat(afterPlateau.energyWh()).isEqualTo(600);
    }

    @Test
    void completedSessionKeepsTheLastEnergyTimeSoIdleTimeIsStopMinusThat() {
        Instant lastEnergy = T0.plusSeconds(600);
        var charging = new ChargingSession(NEW_ID, "CF-001", 42, 1, "CARD-1", Status.ACTIVE, T0, null, 1000L, null,
                600L, lastEnergy);

        Transition t = SessionLifecycle.onStopped(Optional.of(charging), stopped(1600), NEW_ID);

        assertThat(t.session().lastEnergyAt()).isEqualTo(lastEnergy);
        assertThat(t.session().stoppedAt()).isEqualTo(T1);
    }

    @Test
    void stopReadingAboveTheLastMeterReadingCountsAsEnergyUntilTheStop() {
        var charging = new ChargingSession(NEW_ID, "CF-001", 42, 1, "CARD-1", Status.ACTIVE, T0, null, 1000L, null,
                600L, T0.plusSeconds(600));

        Transition t = SessionLifecycle.onStopped(Optional.of(charging), stopped(2500), NEW_ID);

        assertThat(t.session().lastEnergyAt()).isEqualTo(T1);
    }

    @Test
    void startCreatesAnActiveSessionWithZeroEnergy() {
        Transition t = SessionLifecycle.onStarted(Optional.empty(), started(1000), NEW_ID);

        assertThat(t.kind()).isEqualTo(Kind.CREATED);
        assertThat(t.session()).isEqualTo(active(1000, 0));
    }

    @Test
    void meterValuesUpdateEnergyRelativeToTheStartReading() {
        Transition t = SessionLifecycle.onMeterValues(Optional.of(active(1000, 0)), meter(42L, 1600));

        assertThat(t.kind()).isEqualTo(Kind.UPDATED);
        assertThat(t.session().energyWh()).isEqualTo(600);
    }

    @Test
    void staleMeterValuesAreIgnored() {
        Transition t = SessionLifecycle.onMeterValues(Optional.of(active(1000, 600)), meter(42L, 1300));

        assertThat(t.kind()).isEqualTo(Kind.IGNORED);
        assertThat(t.note()).contains("Stale");
    }

    @Test
    void meterValuesBeforeStartAreIgnoredNotFatal() {
        Transition t = SessionLifecycle.onMeterValues(Optional.empty(), meter(42L, 1300));

        assertThat(t.kind()).isEqualTo(Kind.IGNORED);
        assertThat(t.session()).isNull();
    }

    @Test
    void meterValuesWithoutTransactionIdAreIgnored() {
        assertThat(SessionLifecycle.onMeterValues(Optional.of(active(1000, 0)), meter(null, 1300)).kind())
                .isEqualTo(Kind.IGNORED);
    }

    @Test
    void meterValuesBelowStartReadingAreIgnored() {
        assertThat(SessionLifecycle.onMeterValues(Optional.of(active(1000, 0)), meter(42L, 900)).kind())
                .isEqualTo(Kind.IGNORED);
    }

    @Test
    void stopCompletesTheSessionWithFinalEnergy() {
        Transition t = SessionLifecycle.onStopped(Optional.of(active(1000, 600)), stopped(2500), NEW_ID);

        assertThat(t.kind()).isEqualTo(Kind.COMPLETED);
        assertThat(t.session().status()).isEqualTo(Status.COMPLETED);
        assertThat(t.session().energyWh()).isEqualTo(1500);
        assertThat(t.session().meterStopWh()).isEqualTo(2500);
        assertThat(t.session().stoppedAt()).isEqualTo(T1);
        assertThat(t.session().startedAt()).isEqualTo(T0);
    }

    @Test
    void stopWithoutStartCreatesAnIncompleteStub() {
        Transition t = SessionLifecycle.onStopped(Optional.empty(), stopped(2500), NEW_ID);

        assertThat(t.kind()).isEqualTo(Kind.CREATED);
        assertThat(t.session().status()).isEqualTo(Status.INCOMPLETE);
        assertThat(t.session().startedAt()).isNull();
        assertThat(t.session().energyWh()).isNull();
        assertThat(t.session().meterStopWh()).isEqualTo(2500);
    }

    @Test
    void lateStartCompletesAnIncompleteStub() {
        ChargingSession stub = SessionLifecycle.onStopped(Optional.empty(), stopped(2500), NEW_ID).session();

        Transition t = SessionLifecycle.onStarted(Optional.of(stub), started(1000), UUID.randomUUID());

        assertThat(t.kind()).isEqualTo(Kind.COMPLETED);
        assertThat(t.session().id()).isEqualTo(NEW_ID);
        assertThat(t.session().energyWh()).isEqualTo(1500);
        assertThat(t.session().startedAt()).isEqualTo(T0);
        assertThat(t.session().stoppedAt()).isEqualTo(T1);
        assertThat(t.session().connectorId()).isEqualTo(1);
    }

    @Test
    void repeatedStartOrStopIsIgnored() {
        var completed = SessionLifecycle.onStopped(Optional.of(active(1000, 0)), stopped(2000), NEW_ID).session();

        assertThat(SessionLifecycle.onStarted(Optional.of(active(1000, 0)), started(1000), NEW_ID).kind())
                .isEqualTo(Kind.IGNORED);
        assertThat(SessionLifecycle.onStopped(Optional.of(completed), stopped(2000), NEW_ID).kind())
                .isEqualTo(Kind.IGNORED);
        assertThat(SessionLifecycle.onMeterValues(Optional.of(completed), meter(42L, 3000)).kind())
                .isEqualTo(Kind.IGNORED);
    }

    @Test
    void meterStopBelowMeterStartIsPoison() {
        assertThatThrownBy(() -> SessionLifecycle.onStopped(Optional.of(active(5000, 0)), stopped(4000), NEW_ID))
                .isInstanceOf(PoisonEventException.class);
    }

    @Test
    void lateStartWithMeterAboveStopIsPoison() {
        ChargingSession stub = SessionLifecycle.onStopped(Optional.empty(), stopped(2500), NEW_ID).session();

        assertThatThrownBy(() -> SessionLifecycle.onStarted(Optional.of(stub), started(9000), UUID.randomUUID()))
                .isInstanceOf(PoisonEventException.class);
    }
}
