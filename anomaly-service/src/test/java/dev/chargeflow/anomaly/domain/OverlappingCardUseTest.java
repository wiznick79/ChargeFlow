package dev.chargeflow.anomaly.domain;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static dev.chargeflow.anomaly.domain.Facts.T0;
import static dev.chargeflow.anomaly.domain.Facts.fact;
import static org.assertj.core.api.Assertions.assertThat;

class OverlappingCardUseTest {

    private final OverlappingCardUse rule = new OverlappingCardUse();
    private final Facts.InMemoryHistory history = new Facts.InMemoryHistory();

    @Test
    void theSameCardAtTwoStationsAtTheSameTimeIsHighOnTheSessionThatArrivesLater() {
        var first = fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(1800), 5_000);
        var second = fact("CF-002", "CARD-001", T0.plusSeconds(600), T0.plusSeconds(600), T0.plusSeconds(2400), 5_000);

        assertThat(rule.evaluate(first, history)).isEmpty();
        history.remember(first);
        List<Finding> findings = rule.evaluate(second, history);

        assertThat(findings).hasSize(1);
        Finding finding = findings.get(0);
        assertThat(finding.rule()).isEqualTo("OVERLAPPING_CARD_USE");
        assertThat(finding.severity()).isEqualTo(Severity.HIGH);
        assertThat(finding.sessionId()).isEqualTo(second.sessionId());
        assertThat(finding.detail()).containsEntry("idTag", "CARD-001").containsEntry("otherSessionCount", 1);
        // symmetry: the finding names the other session, so a reader of either row can find both
        assertThat(finding.detail().get("otherSessions")).asList().singleElement().isEqualTo(Map.of(
                "sessionId", first.sessionId().toString(), "stationId", "CF-001",
                "startedAt", T0.toString(), "stoppedAt", T0.plusSeconds(1800).toString()));
    }

    @Test
    void arrivalOrderDoesNotMatterTheLaterArrivingSessionGetsTheFinding() {
        var earlier = fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(1800), 5_000);
        var later = fact("CF-002", "CARD-001", T0.plusSeconds(600), T0.plusSeconds(600), T0.plusSeconds(2400), 5_000);

        history.remember(later);   // the later-starting session arrives first
        List<Finding> findings = rule.evaluate(earlier, history);

        assertThat(findings).singleElement().satisfies(f -> assertThat(f.sessionId()).isEqualTo(earlier.sessionId()));
    }

    @Test
    void touchingIntervalsDoNotOverlap() {
        var first = fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(1800), 5_000);
        var second = fact("CF-002", "CARD-001", T0.plusSeconds(1800), T0.plusSeconds(1800), T0.plusSeconds(3600), 5_000);
        history.remember(first);

        assertThat(rule.evaluate(second, history)).isEmpty();   // stop of one equals start of the other
    }

    @Test
    void theSameStationIsNotAnOverlap() {
        var first = fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(1800), 5_000);
        var second = fact("CF-001", "CARD-001", T0.plusSeconds(600), T0.plusSeconds(600), T0.plusSeconds(2400), 5_000);
        history.remember(first);

        assertThat(rule.evaluate(second, history)).isEmpty();
    }

    @Test
    void anotherCardIsNotAnOverlap() {
        var first = fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(1800), 5_000);
        var second = fact("CF-002", "CARD-002", T0.plusSeconds(600), T0.plusSeconds(600), T0.plusSeconds(2400), 5_000);
        history.remember(first);

        assertThat(rule.evaluate(second, history)).isEmpty();
    }

    @Test
    void sessionsWithoutACardAreIgnored() {
        var first = fact("CF-001", null, T0, T0, T0.plusSeconds(1800), 5_000);
        var second = fact("CF-002", null, T0.plusSeconds(600), T0.plusSeconds(600), T0.plusSeconds(2400), 5_000);
        history.remember(first);

        assertThat(rule.evaluate(second, history)).isEmpty();
    }

    @Test
    void severalOverlapsGiveOneFindingListingThemAll() {
        var a = fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(1800), 5_000);
        var b = fact("CF-003", "CARD-001", T0.plusSeconds(100), T0.plusSeconds(100), T0.plusSeconds(1000), 5_000);
        var arriving = fact("CF-002", "CARD-001", T0.plusSeconds(600), T0.plusSeconds(600), T0.plusSeconds(2400), 5_000);
        history.remember(a);
        history.remember(b);

        assertThat(rule.evaluate(arriving, history)).singleElement()
                .satisfies(f -> assertThat(f.detail().get("otherSessions")).asList().hasSize(2));
    }

    @Test
    void theListedOverlapsAreCappedAtTenAndTheTotalIsCounted() {
        // 12 sessions at 12 other stations, each overlapping the arriving one; started one minute apart
        for (int i = 0; i < 12; i++) {
            history.remember(fact("CF-1" + i, "CARD-001", T0.plusSeconds(60L * i), T0, T0.plusSeconds(7200), 5_000));
        }
        var arriving = fact("CF-002", "CARD-001", T0.plusSeconds(1800), T0.plusSeconds(1800), T0.plusSeconds(3600), 5_000);

        Finding finding = rule.evaluate(arriving, history).get(0);

        assertThat(finding.detail()).containsEntry("otherSessionCount", 12);
        List<?> listed = (List<?>) finding.detail().get("otherSessions");
        assertThat(listed).hasSize(10);
        // earliest first: the 10 listed are the stations CF-10 .. CF-19
        assertThat(((Map<?, ?>) listed.get(0)).get("stationId")).isEqualTo("CF-10");
        assertThat(((Map<?, ?>) listed.get(9)).get("stationId")).isEqualTo("CF-19");
    }

    @Test
    void theSessionItselfIsNeverItsOwnOverlap() {
        var session = fact("CF-001", "CARD-001", T0, T0, T0.plusSeconds(1800), 5_000);
        history.remember(session);   // a redelivery of the same session

        assertThat(rule.evaluate(session, history)).isEmpty();
    }
}
