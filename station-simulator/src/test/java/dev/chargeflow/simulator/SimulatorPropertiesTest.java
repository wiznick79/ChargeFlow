package dev.chargeflow.simulator;

import dev.chargeflow.common.StationSecrets;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SimulatorPropertiesTest {

    private static final String SEED = "0123456789abcdef0123456789abcdef";

    private static SimulatorProperties props(int stations, int firstStationIndex) {
        return props(stations, firstStationIndex, "", "");
    }

    private static SimulatorProperties props(int stations, int firstStationIndex, String password, String seed) {
        return new SimulatorProperties(true, "ws://unused", stations, "CF-", 2, Duration.ofSeconds(5), 12,
                Duration.ofSeconds(10), 0, 60, Duration.ofSeconds(10), 10, null,
                List.of("CARD-001", "CARD-002", "CARD-003"), new SimulatorProperties.Failure(0, 0, 0), password,
                firstStationIndex, seed);
    }

    @Test
    void stationIdsDefaultToOneBased() {
        assertThat(props(3, 1).stationIds()).containsExactly("CF-001", "CF-002", "CF-003");
    }

    @Test
    void firstStationIndexOffsetsTheNumbering() {
        assertThat(props(2, 5).stationIds()).containsExactly("CF-005", "CF-006");
    }

    @Test
    void firstStationIndexMustBePositive() {
        assertThatThrownBy(() -> props(1, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firstStationIndex");
    }

    @Test
    void explicitPasswordWinsOverSeed() {
        assertThat(props(1, 1, "explicit", SEED).passwordFor("CF-001")).isEqualTo("explicit");
    }

    @Test
    void seedDerivesADifferentPasswordPerStation() {
        var p = props(2, 1, "", SEED);

        assertThat(p.passwordFor("CF-001")).isEqualTo(StationSecrets.derive(SEED, "CF-001"));
        assertThat(p.passwordFor("CF-002")).isEqualTo(StationSecrets.derive(SEED, "CF-002"));
        assertThat(p.passwordFor("CF-001")).isNotEqualTo(p.passwordFor("CF-002"));
    }

    @Test
    void noPasswordAndNoSeedGivesBlank() {
        assertThat(props(1, 1, "", "").passwordFor("CF-001")).isEmpty();
    }

    /** Binding must not fail on a short seed (Boot's failure analyzer could echo the bound value). */
    @Test
    void shortSeedBindsButPasswordDerivationFailsWithoutEchoingIt() {
        var p = props(1, 1, "", "too-short-seed");

        assertThatThrownBy(() -> p.passwordFor("CF-001"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("seed")
                .hasMessageNotContaining("too-short-seed");
    }
}
