package dev.chargeflow.simulator;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SimulatorPropertiesTest {

    private static SimulatorProperties props(int stations, int firstStationIndex) {
        return new SimulatorProperties(true, "ws://unused", stations, "CF-", 2, Duration.ofSeconds(5), 12,
                Duration.ofSeconds(10), 0, 60, Duration.ofSeconds(10), 10, null,
                List.of("CARD-001", "CARD-002", "CARD-003"), new SimulatorProperties.Failure(0, 0, 0), "",
                firstStationIndex);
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
}
