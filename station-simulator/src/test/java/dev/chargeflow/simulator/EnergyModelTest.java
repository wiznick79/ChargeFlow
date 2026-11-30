package dev.chargeflow.simulator;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class EnergyModelTest {

    @Test
    void energyMatchesPowerTimesTimeWithinJitter() {
        // 7.4 kW for one simulated hour is about 7400 Wh (±5%)
        long wh = EnergyModel.deltaWh(7_400, 3_600, new Random(1));

        assertThat(wh).isBetween(7_030L, 7_770L);
    }

    @Test
    void energyIsNeverNegativeAndScalesWithTime() {
        var random = new Random(7);
        for (int i = 0; i < 1_000; i++) {
            assertThat(EnergyModel.deltaWh(3_700, 300, random)).isBetween(293L, 325L);
        }
    }

    @Test
    void sameSeedGivesSameSequence() {
        var a = new Random(42);
        var b = new Random(42);
        for (int i = 0; i < 20; i++) {
            assertThat(EnergyModel.deltaWh(11_000, 300, a)).isEqualTo(EnergyModel.deltaWh(11_000, 300, b));
        }
    }

    @Test
    void reportedPowerIsConsistentWithEnergy() {
        assertThat(EnergyModel.powerW(617, 300)).isEqualTo(7_404);
    }

    @Test
    void pickedPowerIsAStandardLevel() {
        var random = new Random(3);
        for (int i = 0; i < 100; i++) {
            assertThat(EnergyModel.pickPowerW(random)).isIn(3_700, 7_400, 11_000, 22_000);
        }
    }
}
