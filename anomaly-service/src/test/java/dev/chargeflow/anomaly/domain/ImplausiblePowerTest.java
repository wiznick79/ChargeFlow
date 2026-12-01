package dev.chargeflow.anomaly.domain;

import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.chargeflow.anomaly.domain.Facts.T0;
import static dev.chargeflow.anomaly.domain.Facts.fact;
import static org.assertj.core.api.Assertions.assertThat;

class ImplausiblePowerTest {

    private final ImplausiblePower rule = new ImplausiblePower(350, 10);
    private final SessionHistory noHistory = (idTag, from, to) -> List.of();

    @Test
    void averagePowerAboveTheLimitIsHigh() {
        // 100 kWh in 10 minutes = 600 kW
        var session = fact("CF-001", "CARD-001", T0, T0.plusSeconds(600), T0.plusSeconds(600), 100_000);

        List<Finding> findings = rule.evaluate(session, noHistory);

        assertThat(findings).hasSize(1);
        Finding finding = findings.get(0);
        assertThat(finding.rule()).isEqualTo("IMPLAUSIBLE_POWER");
        assertThat(finding.severity()).isEqualTo(Severity.HIGH);
        assertThat(finding.sessionId()).isEqualTo(session.sessionId());
        assertThat(finding.detail()).containsEntry("limitKw", 350.0).containsEntry("windowSeconds", 600L);
        assertThat(((Number) finding.detail().get("averagePowerKw")).doubleValue()).isEqualTo(600.0);
    }

    @Test
    void exactlyAtTheLimitIsNotAFinding() {
        // 350 kW for one hour = 350 000 Wh
        var atLimit = fact("CF-001", "CARD-001", T0, T0.plusSeconds(3600), T0.plusSeconds(3600), 350_000);
        var justOver = fact("CF-001", "CARD-001", T0, T0.plusSeconds(3600), T0.plusSeconds(3600), 350_001);

        assertThat(rule.evaluate(atLimit, noHistory)).isEmpty();
        assertThat(rule.evaluate(justOver, noHistory)).hasSize(1);
    }

    @Test
    void aChargingWindowUnderTheMinimumIsIgnored() {
        // 5 kWh in 9 s would be 2000 kW, but a window this short is rounding noise
        var shortWindow = fact("CF-001", "CARD-001", T0, T0.plusSeconds(9), T0.plusSeconds(60), 5_000);
        var minimumWindow = fact("CF-001", "CARD-001", T0, T0.plusSeconds(10), T0.plusSeconds(60), 5_000);

        assertThat(rule.evaluate(shortWindow, noHistory)).isEmpty();
        assertThat(rule.evaluate(minimumWindow, noHistory)).hasSize(1);   // 1800 kW over exactly 10 s
    }

    @Test
    void theWindowEndsWhenChargingEndedNotWhenTheSessionWasStopped() {
        // 40 kWh in 10 min of charging = 240 kW; the car then sat plugged in for 2 h. Over the whole
        // stay it would be 19 kW, over a 3 min window 800 kW: only the charging window counts.
        var plausible = fact("CF-001", "CARD-001", T0, T0.plusSeconds(600), T0.plusSeconds(600 + 7200), 40_000);
        var implausible = fact("CF-001", "CARD-001", T0, T0.plusSeconds(180), T0.plusSeconds(180 + 7200), 40_000);

        assertThat(rule.evaluate(plausible, noHistory)).isEmpty();
        assertThat(rule.evaluate(implausible, noHistory)).hasSize(1);
    }

    @Test
    void aMissingChargingEndFallsBackToTheStopTime() {
        var session = fact("CF-001", "CARD-001", T0, null, T0.plusSeconds(600), 100_000);

        assertThat(rule.evaluate(session, noHistory)).hasSize(1);
        assertThat(rule.evaluate(fact("CF-001", "CARD-001", T0, null, T0.plusSeconds(3600), 100_000), noHistory))
                .isEmpty();   // 100 kW
    }

    @Test
    void aNegativeWindowIsNotAFinding() {
        // charging "ended" before it started: a bad clock, not a power reading; also with a zero minimum
        var backwards = fact("CF-001", "CARD-001", T0, T0.minusSeconds(600), T0.plusSeconds(60), 100_000);

        assertThat(rule.evaluate(backwards, noHistory)).isEmpty();
        assertThat(new ImplausiblePower(350, 0).evaluate(backwards, noHistory)).isEmpty();
    }

    @Test
    void thresholdsAreConfigurable() {
        var strict = new ImplausiblePower(10, 60);
        var session = fact("CF-001", "CARD-001", T0, T0.plusSeconds(3600), T0.plusSeconds(3600), 11_000);

        assertThat(strict.evaluate(session, noHistory)).hasSize(1);
        assertThat(strict.evaluate(fact("CF-001", "CARD-001", T0, T0.plusSeconds(59), T0.plusSeconds(59), 11_000),
                noHistory)).isEmpty();
    }
}
