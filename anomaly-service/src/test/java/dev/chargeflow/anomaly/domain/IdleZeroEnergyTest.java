package dev.chargeflow.anomaly.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static dev.chargeflow.anomaly.domain.Facts.T0;
import static dev.chargeflow.anomaly.domain.Facts.fact;
import static org.assertj.core.api.Assertions.assertThat;

class IdleZeroEnergyTest {

    private final IdleZeroEnergy rule = new IdleZeroEnergy(Duration.ofMinutes(30));
    private final SessionHistory noHistory = (idTag, from, to) -> List.of();

    @Test
    void noEnergyForMoreThanThirtyMinutesIsMedium() {
        var session = fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(31 * 60), 0);

        List<Finding> findings = rule.evaluate(session, noHistory);

        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).rule()).isEqualTo("IDLE_ZERO_ENERGY");
        assertThat(findings.get(0).severity()).isEqualTo(Severity.MEDIUM);
        assertThat(findings.get(0).sessionId()).isEqualTo(session.sessionId());
        assertThat(findings.get(0).detail()).containsEntry("durationSeconds", 31 * 60L).containsEntry("energyWh", 0L);
    }

    @Test
    void exactlyThirtyMinutesIsNotAFinding() {
        assertThat(rule.evaluate(fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(30 * 60), 0), noHistory)).isEmpty();
        assertThat(rule.evaluate(fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(30 * 60 + 1), 0), noHistory))
                .hasSize(1);
    }

    @Test
    void aSessionThatDeliveredEnergyIsNotAFinding() {
        assertThat(rule.evaluate(fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(3 * 3600), 1), noHistory)).isEmpty();
    }

    @Test
    void aMissingChargingEndIsTolerated() {
        var session = fact("CF-001", "CARD-001", T0, null, T0.plusSeconds(3600), 0);

        assertThat(rule.evaluate(session, noHistory)).hasSize(1);
    }

    @Test
    void theThresholdIsConfigurable() {
        var strict = new IdleZeroEnergy(Duration.ofMinutes(5));

        assertThat(strict.evaluate(fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(6 * 60), 0), noHistory)).hasSize(1);
    }
}
