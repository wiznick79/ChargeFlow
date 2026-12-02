package dev.chargeflow.simulator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Starts one virtual thread per simulated station when the application starts. */
public class SimulatorRunner implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(SimulatorRunner.class);

    private final SimulatorProperties props;
    private final Clock clock;
    private final List<SimulatedStation> stations = new ArrayList<>();
    private ExecutorService executor;
    private volatile boolean running;

    public SimulatorRunner(SimulatorProperties props, Clock clock) {
        this.props = props;
        this.clock = clock;
    }

    @Override
    public void start() {
        props.passwordFor(props.stationId(props.firstStationIndex())); // fail fast on a too-short seed
        long baseSeed = props.seed() != null ? props.seed() : System.nanoTime();
        log.info("Starting {} stations against {} (seed {}{})", props.stations(), props.gatewayUrl(), baseSeed,
                props.seed() != null ? ", deterministic" : "");
        if (props.stations() > props.idTags().size()) {
            log.warn("{} stations but only {} id-tags: stations share cards, so one card can be in use at two "
                    + "stations at once and the anomaly rule OverlappingCardUse can fire", props.stations(),
                    props.idTags().size());
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        for (int k = 0; k < props.stations(); k++) {
            var station = createStation(k, baseSeed);
            stations.add(station);
            executor.submit(station);
        }
        running = true;
    }

    /**
     * The k-th station (zero-based) of this simulator instance; it is not started. Its card follows the
     * station number (CF-002 uses the second id-tag), not k, so simulators that each run one station
     * (first-station-index = n) do not all use the first card at once.
     */
    SimulatedStation createStation(int k, long baseSeed) {
        int number = props.firstStationIndex() + k;
        String id = props.stationId(number);
        var link = new OcppClient(id, props.gatewayUrl(), props.callTimeout(), props.passwordFor(id));
        return new SimulatedStation(id, props, link, clock, baseSeed + number, number - 1);
    }

    @Override
    public void stop() {
        stations.forEach(SimulatedStation::stop);
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
