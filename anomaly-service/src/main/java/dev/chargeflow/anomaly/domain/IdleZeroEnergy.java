package dev.chargeflow.anomaly.domain;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * No energy at all, yet the session lasted longer than the threshold: a connector blocked by a car
 * that is not charging, or a session nobody stopped. Duration is {@code startedAt} to {@code stoppedAt}
 * (with no energy there is no charging window to speak of); exactly at the threshold is not a finding.
 */
public class IdleZeroEnergy implements AnomalyRule {

    public static final String NAME = "IDLE_ZERO_ENERGY";

    private final Duration threshold;

    public IdleZeroEnergy(Duration threshold) {
        this.threshold = threshold;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<Finding> evaluate(SessionFact fact, SessionHistory history) {
        if (fact.energyWh() != 0) {
            return List.of();
        }
        Duration duration = Duration.between(fact.startedAt(), fact.stoppedAt());
        if (duration.compareTo(threshold) <= 0) {
            return List.of();
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("stationId", fact.stationId());
        detail.put("energyWh", fact.energyWh());
        detail.put("durationSeconds", duration.toSeconds());
        detail.put("thresholdSeconds", threshold.toSeconds());
        return List.of(new Finding(NAME, Severity.MEDIUM, fact.sessionId(), detail));
    }
}
