package dev.chargeflow.simulator;

import dev.chargeflow.common.StationSecrets;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * Simulator configuration ({@code chargeflow.simulator.*}).
 *
 * <p>Time model: every {@code messageInterval} of real time the station reports one meter reading
 * that stands for {@code messageInterval × timeAcceleration} of charging, so a short demo run still
 * produces realistic energy amounts. Message timestamps follow this simulated time within a session.
 *
 * <p>After charging, a car stays plugged in for a random 0..{@code maxIdleMinutes} simulated minutes
 * before the transaction is stopped (this idle time can be billed).
 *
 * <p>When {@code stationPassword} is set, every station connects with HTTP Basic credentials (username =
 * its station id, password = this value), as the gateway requires with station authentication on. All
 * simulated stations share this one password, so use it with {@code stations=1} (see the README).
 * Alternatively set {@code stationPasswordSeed} (at least 32 characters): each station then derives its own
 * password from the seed and its id, so any number of stations can authenticate. An explicit
 * {@code stationPassword} takes precedence.
 *
 * <p>Station numbering starts at {@code firstStationIndex} (default 1), so several simulator instances can
 * each be a different station (for example {@code CF-005}, {@code CF-006}).
 *
 * <p>Set {@code seed} for deterministic runs: same seed, same stations, same choices and failures.
 */
@ConfigurationProperties("chargeflow.simulator")
public record SimulatorProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("ws://localhost:8080/ocpp") String gatewayUrl,
        @DefaultValue("3") int stations,
        @DefaultValue("CF-") String stationIdPrefix,
        @DefaultValue("2") int connectorsPerStation,
        @DefaultValue("5s") Duration messageInterval,
        @DefaultValue("12") int meterValuesPerSession,
        @DefaultValue("10s") Duration idleBetweenSessions,
        @DefaultValue("0") int sessionsPerStation,
        @DefaultValue("60") int timeAcceleration,
        @DefaultValue("10s") Duration callTimeout,
        @DefaultValue("10") int maxIdleMinutes,
        Long seed,
        @DefaultValue({"CARD-001", "CARD-002", "CARD-003"}) List<String> idTags,
        @DefaultValue Failure failure,
        @DefaultValue("") String stationPassword,
        @DefaultValue("1") int firstStationIndex,
        @DefaultValue("") String stationPasswordSeed) {

    /** Per-tick probabilities (0.0 – 1.0) of injected failures. */
    public record Failure(
            @DefaultValue("0") double disconnectProbability,
            @DefaultValue("0") double faultProbability,
            @DefaultValue("0") double duplicateProbability) {
    }

    public SimulatorProperties {
        if (stations < 1 || connectorsPerStation < 1 || meterValuesPerSession < 1 || timeAcceleration < 1) {
            throw new IllegalArgumentException(
                    "stations, connectorsPerStation, meterValuesPerSession and timeAcceleration must be >= 1");
        }
        if (maxIdleMinutes < 0) {
            throw new IllegalArgumentException("maxIdleMinutes must be >= 0");
        }
        if (idTags.isEmpty()) {
            throw new IllegalArgumentException("at least one idTag is required");
        }
        if (firstStationIndex < 1) {
            throw new IllegalArgumentException("firstStationIndex must be >= 1");
        }
        if (stationPasswordSeed != null && !stationPasswordSeed.isBlank()
                && stationPasswordSeed.length() < StationSecrets.MIN_SEED_LENGTH) {
            throw new IllegalArgumentException(
                    "stationPasswordSeed must be at least " + StationSecrets.MIN_SEED_LENGTH + " characters");
        }
    }

    /** The simulated station ids: {@code firstStationIndex} .. {@code firstStationIndex + stations - 1}. */
    public List<String> stationIds() {
        return java.util.stream.IntStream.range(0, stations).mapToObj(k -> stationId(firstStationIndex + k)).toList();
    }

    /**
     * The password a station connects with: the explicit {@code stationPassword} if set, else one derived
     * from {@code stationPasswordSeed} for this station id, else blank (no Authorization header).
     */
    public String passwordFor(String stationId) {
        if (stationPassword != null && !stationPassword.isBlank()) {
            return stationPassword;
        }
        if (stationPasswordSeed != null && !stationPasswordSeed.isBlank()) {
            return StationSecrets.derive(stationPasswordSeed, stationId);
        }
        return "";
    }

    public String stationId(int index) {
        return "%s%03d".formatted(stationIdPrefix, index);
    }
}
