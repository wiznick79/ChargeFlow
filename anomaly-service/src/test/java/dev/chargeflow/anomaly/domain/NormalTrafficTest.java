package dev.chargeflow.anomaly.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rules must stay quiet on the traffic the dev stack produces. This test does NOT depend on the
 * station-simulator module (controller ruling 3); it rebuilds 50 sessions from constants copied from
 * the simulator, which a change there has to be mirrored by hand:
 *
 * <pre>
 * station-simulator/src/main/resources/application-dev.yml (profile dev, on top of application.yml)
 *   stations: 3                  message-interval: 1s       meter-values-per-session: 8
 *   idle-between-sessions: 3s    seed: 42
 * station-simulator/src/main/resources/application.yml
 *   time-acceleration: 60        (1 real second = 60 simulated seconds)
 *   max-idle-minutes: 10         (car stays plugged in 0..10 simulated minutes after charging)
 *   id-tags: CARD-001, CARD-002, CARD-003
 * station-simulator EnergyModel
 *   POWER_LEVELS_W = 3_700, 7_400, 11_000, 22_000     deltaWh = round(powerW * seconds / 3600 * jitter)
 *   jitter = 0.95 + 0.10 * nextDouble()   (so +-5 %)
 * SimulatedStation.runSession: charging lasts meter-values-per-session steps of
 *   message-interval * time-acceleration = 60 simulated seconds each, then the stop comes
 *   60 * nextInt(max-idle-minutes + 1) seconds later; chargingEndedAt is the last energy increase.
 * </pre>
 *
 * Derived: a dev session charges for 8 min, plugs in for 0..10 min more, and averages at most
 * 22 kW * 1.05 = 23.1 kW, against a limit of 350 kW (15 times below) and a minimum window of 10 s
 * (48 times above); it always delivers energy, so IdleZeroEnergy (zero energy, over 30 min) cannot
 * fire, and its longest stay (18 min) is below 30 min anyway.
 *
 * <p>Cards: SimulatedStation gives station number {@code i} (zero-based) the card
 * {@code id-tags[i % id-tags.size()]} for its whole lifetime, so with 3 stations and 3 cards no card is
 * ever at two stations. The mapping below is that expression. Had stations shared cards (more stations
 * than cards), OverlappingCardUse would report them; {@link #oneCardAtSeveralStationsIsFlagged} shows
 * the rule fires on the same timeline then.
 */
class NormalTrafficTest {

    // ---- constants mirrored from station-simulator (see the header) -----------------------------
    private static final int STATIONS = 3;
    private static final int METER_VALUES_PER_SESSION = 8;
    private static final long STEP_SECONDS = 1 * 60;   // message-interval 1s * time-acceleration 60
    private static final int MAX_IDLE_MINUTES = 10;
    // one session per station every steps * 1s + idle-between-sessions 3s of real time
    private static final long REAL_SECONDS_BETWEEN_SESSIONS = METER_VALUES_PER_SESSION * 1 + 3;
    private static final long SEED = 42;
    private static final List<String> ID_TAGS = List.of("CARD-001", "CARD-002", "CARD-003");
    private static final int[] POWER_LEVELS_W = {3_700, 7_400, 11_000, 22_000};
    private static final Instant START = Instant.parse("2026-03-01T08:00:00Z");

    private static final int SESSIONS = 50;

    private final List<AnomalyRule> rules = List.of(new ImplausiblePower(350, 10), new OverlappingCardUse(),
            new IdleZeroEnergy(Duration.ofMinutes(30)));

    @Test
    void fiftyNormalSessionsProduceNoFindings() {
        List<SessionFact> sessions = devSessions(false);
        assertThat(sessions).hasSize(SESSIONS);

        var history = new Facts.InMemoryHistory();
        List<Finding> findings = new ArrayList<>();
        for (SessionFact session : sessions) {
            rules.forEach(rule -> findings.addAll(rule.evaluate(session, history)));
            history.remember(session);
        }

        assertThat(findings).isEmpty();
    }

    @Test
    void normalTrafficIsFarFromEveryThreshold() {
        List<SessionFact> sessions = devSessions(false);

        double maxKw = sessions.stream().mapToDouble(s ->
                s.energyWh() / 1000.0 / (Duration.between(s.startedAt(), s.chargingEnd()).toSeconds() / 3600.0))
                .max().orElseThrow();
        long minWindow = sessions.stream()
                .mapToLong(s -> Duration.between(s.startedAt(), s.chargingEnd()).toSeconds()).min().orElseThrow();
        long minEnergy = sessions.stream().mapToLong(SessionFact::energyWh).min().orElseThrow();
        long longestStay = sessions.stream()
                .mapToLong(s -> Duration.between(s.startedAt(), s.stoppedAt()).toSeconds()).max().orElseThrow();

        assertThat(maxKw).isLessThan(350 / 10.0);          // at least 10 times below the power limit
        assertThat(minWindow).isGreaterThan(10 * 10);      // at least 10 times above the minimum window
        assertThat(minEnergy).isPositive();                // zero-energy sessions do not occur
        assertThat(longestStay).isLessThanOrEqualTo((METER_VALUES_PER_SESSION + MAX_IDLE_MINUTES) * 60L);
    }

    @Test
    void oneCardAtSeveralStationsIsFlagged() {
        List<SessionFact> sessions = devSessions(true);

        var history = new Facts.InMemoryHistory();
        var overlap = new OverlappingCardUse();
        long findings = 0;
        for (SessionFact session : sessions) {
            findings += overlap.evaluate(session, history).size();
            history.remember(session);
        }

        // Rule-level check on the same timeline: sessions last 8-18 simulated minutes while a station
        // starts a new one every ~11 real seconds, so with a shared card they overlap across stations.
        assertThat(findings).isPositive();
    }

    /**
     * 50 sessions, stations taking turns the way three station threads interleave: one session per
     * station every {@code REAL_SECONDS_BETWEEN_SESSIONS} of real time; a session's simulated clock
     * starts at the real clock.
     */
    private static List<SessionFact> devSessions(boolean oneCardForAll) {
        Random random = new Random(SEED);
        List<SessionFact> sessions = new ArrayList<>();
        for (int i = 0; i < SESSIONS; i++) {
            int station = i % STATIONS;
            int round = i / STATIONS;
            Instant startedAt = START.plusSeconds(round * REAL_SECONDS_BETWEEN_SESSIONS + station);
            // SimulatedStation: id-tags[stationIndex % id-tags.size()], fixed per station
            String idTag = ID_TAGS.get(oneCardForAll ? 0 : station % ID_TAGS.size());

            int powerW = POWER_LEVELS_W[random.nextInt(POWER_LEVELS_W.length)];
            long energyWh = 0;
            for (int tick = 1; tick <= METER_VALUES_PER_SESSION; tick++) {
                double jitter = 0.95 + 0.10 * random.nextDouble();
                energyWh += Math.round(powerW * (STEP_SECONDS / 3600.0) * jitter);
            }
            Instant chargingEndedAt = startedAt.plusSeconds(METER_VALUES_PER_SESSION * STEP_SECONDS);
            Instant stoppedAt = chargingEndedAt.plusSeconds(60L * random.nextInt(MAX_IDLE_MINUTES + 1));
            sessions.add(new SessionFact(UUID.randomUUID(), UUID.randomUUID(), "CF-00" + (station + 1), idTag,
                    startedAt, stoppedAt, chargingEndedAt, energyWh));
        }
        return sessions;
    }
}
