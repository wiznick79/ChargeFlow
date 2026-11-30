package dev.chargeflow.simulator;

import java.util.Random;

/** Pure charging-energy arithmetic, kept separate so it is trivially testable. */
public final class EnergyModel {

    /** Typical AC charging powers in watts: 1-phase 16A, 1-phase 32A, 3-phase 16A, 3-phase 32A. */
    static final int[] POWER_LEVELS_W = {3_700, 7_400, 11_000, 22_000};

    public static int pickPowerW(Random random) {
        return POWER_LEVELS_W[random.nextInt(POWER_LEVELS_W.length)];
    }

    /**
     * Energy delivered in one step: {@code power × time}, with ±5% jitter so readings are not
     * perfectly linear. Always non-negative, so the meter register only ever increases.
     */
    public static long deltaWh(int powerW, long simulatedSeconds, Random random) {
        double jitter = 0.95 + 0.10 * random.nextDouble();
        return Math.round(powerW * (simulatedSeconds / 3600.0) * jitter);
    }

    /** Actual power for the step, consistent with the energy delivered. */
    public static int powerW(long deltaWh, long simulatedSeconds) {
        return (int) Math.round(deltaWh * 3600.0 / simulatedSeconds);
    }

    private EnergyModel() {
    }
}
