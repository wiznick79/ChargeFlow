package dev.chargeflow.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import dev.chargeflow.common.event.ConnectorStatus;
import dev.chargeflow.common.ocpp.message.AuthorizeRequest;
import dev.chargeflow.common.ocpp.message.BootNotificationRequest;
import dev.chargeflow.common.ocpp.message.HeartbeatRequest;
import dev.chargeflow.common.ocpp.message.MeterValuesRequest;
import dev.chargeflow.common.ocpp.message.StartTransactionRequest;
import dev.chargeflow.common.ocpp.message.StatusNotificationRequest;
import dev.chargeflow.common.ocpp.message.StopTransactionRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Random;

/**
 * One virtual charging station. Boots, then loops through sessions:
 * Preparing → Authorize → StartTransaction → Charging → N × MeterValues → StopTransaction →
 * Finishing → Available. Optionally injects disconnects, faults and duplicate messages.
 */
public final class SimulatedStation implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(SimulatedStation.class);

    private final String stationId;
    private final String idTag; // this station's card, chosen once in the constructor
    private final SimulatorProperties props;
    private final StationLink link;
    private final Clock clock;
    private final Random random;
    private final long[] meterWh; // cumulative energy register per connector (index = connectorId - 1)
    private final Pauser pauser;
    private volatile boolean stopped;
    private int sessionsStarted;

    /** Waiting is injectable so tests do not really sleep. */
    @FunctionalInterface
    public interface Pauser {
        void pause(Duration duration) throws InterruptedException;
    }

    public SimulatedStation(String stationId, SimulatorProperties props, StationLink link, Clock clock, long seed) {
        this(stationId, props, link, clock, seed, 0, Thread::sleep);
    }

    /** @param stationIndex zero-based station number (CF-001 is 0); it selects the station's card */
    public SimulatedStation(String stationId, SimulatorProperties props, StationLink link, Clock clock, long seed,
                            int stationIndex) {
        this(stationId, props, link, clock, seed, stationIndex, Thread::sleep);
    }

    SimulatedStation(String stationId, SimulatorProperties props, StationLink link, Clock clock, long seed,
                     Pauser pauser) {
        this(stationId, props, link, clock, seed, 0, pauser);
    }

    SimulatedStation(String stationId, SimulatorProperties props, StationLink link, Clock clock, long seed,
                     int stationIndex, Pauser pauser) {
        this.stationId = stationId;
        // One card per station, for its whole lifetime. The same card at two stations at once is what the
        // anomaly rule OverlappingCardUse reports (ADR 0013), so cards are only shared when there are more
        // stations than cards (SimulatorRunner warns about that).
        this.idTag = props.idTags().get(stationIndex % props.idTags().size());
        this.props = props;
        this.link = link;
        this.clock = clock;
        this.pauser = pauser;
        this.random = new Random(seed);
        this.meterWh = new long[props.connectorsPerStation()];
        for (int i = 0; i < meterWh.length; i++) {
            meterWh[i] = 1_000 + random.nextInt(50_000);
        }
    }

    /** The connection this station talks to the gateway over. */
    StationLink link() {
        return link;
    }

    /** The card every session of this station uses. */
    public String idTag() {
        return idTag;
    }

    public void stop() {
        stopped = true;
    }

    @Override
    public void run() {
        try {
            while (!stopped && (props.sessionsPerStation() == 0 || sessionsStarted < props.sessionsPerStation())) {
                try {
                    ensureOnline();
                    int connector = 1 + (sessionsStarted % props.connectorsPerStation());
                    sessionsStarted++;
                    runSession(connector);
                    idle();
                } catch (OcppCallException e) {
                    if (stopped) {
                        break;
                    }
                    log.warn("{} lost contact with the gateway: {}", stationId, e.getMessage());
                    link.abort();
                    pause(Duration.ofSeconds(2));
                }
            }
        } finally {
            link.close();
            log.info("{} stopped after {} sessions", stationId, sessionsStarted);
        }
    }

    // ---- connection ----------------------------------------------------------------------------

    private void ensureOnline() {
        while (!stopped && !link.isConnected()) {
            try {
                link.connect();
                boot();
            } catch (OcppCallException e) {
                log.warn("{} cannot reach the gateway: {}", stationId, e.getMessage());
                link.abort();
                pause(Duration.ofSeconds(2));
            }
        }
        if (stopped) {
            throw new OcppCallException("stopped");
        }
    }

    private void boot() {
        JsonNode response = link.call("BootNotification",
                new BootNotificationRequest("ChargeFlow Sim", "SIM-AC22", "1.0.0"), false);
        log.info("{} booted: {}", stationId, response.path("status").asText());
        sendStatus(0, ConnectorStatus.AVAILABLE, "NoError", now());
        for (int connector = 1; connector <= props.connectorsPerStation(); connector++) {
            sendStatus(connector, ConnectorStatus.AVAILABLE, "NoError", now());
        }
    }

    /** Real stations report millisecond timestamps (OCPP); do the same instead of nanoseconds. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    // ---- one charging session --------------------------------------------------------------------

    private void runSession(int connector) {
        int powerW = EnergyModel.pickPowerW(random);
        long stepSeconds = props.messageInterval().toSeconds() * props.timeAcceleration();
        Instant simNow = now();

        sendStatus(connector, ConnectorStatus.PREPARING, "NoError", simNow);
        JsonNode auth = send("Authorize", new AuthorizeRequest(idTag));
        if (!"Accepted".equals(auth.at("/idTagInfo/status").asText())) {
            log.info("{} card {} rejected on connector {}", stationId, idTag, connector);
            sendStatus(connector, ConnectorStatus.AVAILABLE, "NoError", simNow);
            return;
        }

        long meter = meterWh[connector - 1];
        final long meterAtStart = meter;
        JsonNode start = send("StartTransaction", new StartTransactionRequest(connector, idTag, meter, simNow));
        if (!"Accepted".equals(start.at("/idTagInfo/status").asText())) {
            sendStatus(connector, ConnectorStatus.AVAILABLE, "NoError", simNow);
            return;
        }
        long transactionId = start.get("transactionId").asLong();
        log.info("{} session {} started on connector {} ({} W, card {})", stationId, transactionId, connector,
                powerW, idTag);
        sendStatus(connector, ConnectorStatus.CHARGING, "NoError", simNow);

        for (int tick = 1; tick <= props.meterValuesPerSession() && !stopped; tick++) {
            pause(props.messageInterval());
            simNow = simNow.plusSeconds(stepSeconds);

            if (roll(props.failure().disconnectProbability())) {
                log.info("{} injecting a disconnect", stationId);
                link.abort();
                pause(Duration.ofSeconds(1));
                ensureOnline(); // reconnect and boot again, then carry on with the open transaction
                sendStatus(connector, ConnectorStatus.CHARGING, "NoError", simNow);
            }
            if (roll(props.failure().faultProbability())) {
                log.info("{} injecting a fault; ending session {}", stationId, transactionId);
                sendStatus(connector, ConnectorStatus.FAULTED, "GroundFailure", simNow);
                send("StopTransaction", new StopTransactionRequest(transactionId, idTag, meter, simNow, "EmergencyStop"));
                meterWh[connector - 1] = meter;
                pause(props.messageInterval());
                sendStatus(connector, ConnectorStatus.AVAILABLE, "NoError", simNow);
                return;
            }

            long delta = EnergyModel.deltaWh(powerW, stepSeconds, random);
            meter += delta;
            send("MeterValues", meterValues(connector, transactionId, simNow, meter,
                    EnergyModel.powerW(delta, stepSeconds)));
        }

        // Charging is done, but the driver leaves the car plugged in for a while before the session
        // is stopped. This idle time is what an idle fee is charged for.
        Instant stoppedAt = simNow.plusSeconds(60L * random.nextInt(props.maxIdleMinutes() + 1));
        sendStatus(connector, ConnectorStatus.FINISHING, "NoError", simNow);
        send("StopTransaction", new StopTransactionRequest(transactionId, idTag, meter, stoppedAt, "Local"));
        meterWh[connector - 1] = meter;
        sendStatus(connector, ConnectorStatus.AVAILABLE, "NoError", stoppedAt);
        log.info("{} session {} finished: {} Wh delivered", stationId, transactionId, meter - meterAtStart);
    }

    private static MeterValuesRequest meterValues(int connector, long transactionId, Instant at, long energyWh,
                                                  int powerW) {
        var energy = new MeterValuesRequest.SampledValue(Long.toString(energyWh), "Sample.Periodic",
                MeterValuesRequest.ENERGY, "Wh");
        var power = new MeterValuesRequest.SampledValue(Integer.toString(powerW), "Sample.Periodic",
                MeterValuesRequest.POWER, "W");
        return new MeterValuesRequest(connector, transactionId,
                List.of(new MeterValuesRequest.MeterValue(at, List.of(energy, power))));
    }

    private void idle() {
        link.call("Heartbeat", new HeartbeatRequest(), false);
        pause(props.idleBetweenSessions());
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private void sendStatus(int connector, ConnectorStatus status, String errorCode, Instant at) {
        send("StatusNotification", new StatusNotificationRequest(connector, errorCode,
                StatusNotificationRequest.wireName(status), at));
    }

    /** Sends a CALL, occasionally twice with the same unique id to exercise the gateway's idempotency. */
    private JsonNode send(String action, Object payload) {
        return link.call(action, payload, roll(props.failure().duplicateProbability()));
    }

    /** Always consumes one random number so a seeded run is reproducible regardless of probabilities. */
    private boolean roll(double probability) {
        return random.nextDouble() < probability;
    }

    private void pause(Duration duration) {
        if (stopped) {
            return;
        }
        try {
            pauser.pause(duration);
        } catch (InterruptedException e) {
            stopped = true;
            Thread.currentThread().interrupt();
        }
    }

    /** Used by tests to read the final meter register of a connector. */
    long meterWh(int connector) {
        return meterWh[connector - 1];
    }
}
