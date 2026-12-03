package dev.chargeflow.simulator;

import dev.chargeflow.common.StationSecrets;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SimulatorRunnerTest {

    private static final String SEED = "0123456789abcdef0123456789abcdef";

    private static SimulatorProperties props(int stations, int firstStationIndex) {
        return props(stations, firstStationIndex, "");
    }

    private static SimulatorProperties props(int stations, int firstStationIndex, String seed) {
        return new SimulatorProperties(true, "ws://unused", stations, "CF-", 2, Duration.ofSeconds(5), 1,
                Duration.ofSeconds(1), 1, 60, Duration.ofSeconds(1), 10, 42L,
                List.of("CARD-001", "CARD-002", "CARD-003"), new SimulatorProperties.Failure(0, 0, 0), "",
                firstStationIndex, seed);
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

    @Test
    void createStationUsesThePerStationPassword() {
        var runner = new SimulatorRunner(props(2, 1, SEED), Clock.systemUTC());

        for (int k = 0; k < 2; k++) {
            String id = "CF-00" + (k + 1);
            String expected = "Basic " + Base64.getEncoder().encodeToString(
                    (id + ":" + StationSecrets.derive(SEED, id)).getBytes(StandardCharsets.UTF_8));
            assertThat(((OcppClient) runner.createStation(k, 1).link()).authorizationHeader()).isEqualTo(expected);
        }
    }

    @Test
    void withoutSeedOrPasswordNoAuthorizationHeaderIsSent() {
        var runner = new SimulatorRunner(props(1, 1), Clock.systemUTC());

        assertThat(((OcppClient) runner.createStation(0, 1).link()).authorizationHeader()).isNull();
    }

    @Test
    void startFailsFastOnAShortSeedWithoutEchoingIt() {
        var runner = new SimulatorRunner(props(1, 1, "too-short-seed"), Clock.systemUTC());

        assertThatThrownBy(runner::start)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("seed")
                .hasMessageNotContaining("too-short-seed");
        assertThat(runner.isRunning()).isFalse();
    }
}
