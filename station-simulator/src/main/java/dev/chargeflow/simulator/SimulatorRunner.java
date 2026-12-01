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
        long baseSeed = props.seed() != null ? props.seed() : System.nanoTime();
        log.info("Starting {} stations against {} (seed {}{})", props.stations(), props.gatewayUrl(), baseSeed,
                props.seed() != null ? ", deterministic" : "");
        if (props.stations() > props.idTags().size()) {
            log.warn("{} stations but only {} id-tags: stations share cards, so one card can be in use at two "
                    + "stations at once and the anomaly rule OverlappingCardUse can fire", props.stations(),
                    props.idTags().size());
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        for (int i = 1; i <= props.stations(); i++) {
            String id = props.stationId(i);
            var link = new OcppClient(id, props.gatewayUrl(), props.callTimeout(), props.stationPassword());
            var station = new SimulatedStation(id, props, link, clock, baseSeed + i, i - 1);
            stations.add(station);
            executor.submit(station);
        }
        running = true;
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
