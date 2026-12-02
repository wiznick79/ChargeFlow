package dev.chargeflow.simulator;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class SimulatorRunnerTest {

    private static SimulatorProperties props(int stations, int firstStationIndex) {
        return new SimulatorProperties(true, "ws://unused", stations, "CF-", 2, Duration.ofSeconds(5), 1,
                Duration.ofSeconds(1), 1, 60, Duration.ofSeconds(1), 10, 42L,
                List.of("CARD-001", "CARD-002", "CARD-003"), new SimulatorProperties.Failure(0, 0, 0), "",
                firstStationIndex);
    }

    private static List<String> cards(SimulatorProperties props) {
        var runner = new SimulatorRunner(props, Clock.systemUTC());
        return IntStream.range(0, props.stations()).mapToObj(k -> runner.createStation(k, 1).idTag()).toList();
    }

    @Test
    void defaultFirstStationIndexGivesEachStationItsOwnCard() {
        assertThat(cards(props(3, 1))).containsExactly("CARD-001", "CARD-002", "CARD-003");
    }

    /** azure-demo-traffic runs one station per simulator (stations=1, first-station-index=n). */
    @Test
    void theCardFollowsTheStationNumberNotThePositionInThisInstance() {
        assertThat(cards(props(1, 2))).containsExactly("CARD-002");
        assertThat(cards(props(1, 3))).containsExactly("CARD-003");
        assertThat(cards(props(2, 3))).containsExactly("CARD-003", "CARD-001");
    }
}
