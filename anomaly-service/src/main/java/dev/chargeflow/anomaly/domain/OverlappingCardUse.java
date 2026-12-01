package dev.chargeflow.anomaly.domain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The same card in use at two different stations at the same time: a cloned card, or a shared one.
 *
 * <p>Evaluated when a session arrives, against the sessions seen before. Intervals are
 * {@code [startedAt, stoppedAt]} and overlap when each starts before the other stops; touching
 * intervals (one stops exactly when the other starts) do not. The same station does not count (a
 * second session there is a different problem), and a session without a card is ignored. The finding
 * is on the arriving session and lists the sessions it overlaps, earliest first, at most
 * {@value #MAX_LISTED} of them plus the total as {@code otherSessionCount} (one finding, because a
 * finding is unique per session and rule), so a reader of the row can find the other side.
 */
public class OverlappingCardUse implements AnomalyRule {

    public static final String NAME = "OVERLAPPING_CARD_USE";

    /** At most this many overlapped sessions are listed in the detail; {@code otherSessionCount} has the total. */
    static final int MAX_LISTED = 10;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<Finding> evaluate(SessionFact fact, SessionHistory history) {
        if (fact.idTag() == null) {
            return List.of();
        }
        List<SessionFact> overlapping = new ArrayList<>();
        for (SessionFact other : history.sessionsOfCard(fact.idTag(), fact.startedAt(), fact.stoppedAt())) {
            boolean sameSession = other.sessionId().equals(fact.sessionId());
            boolean sameStation = other.stationId().equals(fact.stationId());
            boolean intersects = fact.startedAt().isBefore(other.stoppedAt())
                    && other.startedAt().isBefore(fact.stoppedAt());
            if (!sameSession && !sameStation && intersects) {
                overlapping.add(other);
            }
        }
        if (overlapping.isEmpty()) {
            return List.of();
        }
        // earliest first, so the listed ones do not depend on the order the history returns them in
        overlapping.sort(Comparator.comparing(SessionFact::startedAt).thenComparing(SessionFact::sessionId));
        List<Object> others = new ArrayList<>();
        for (SessionFact other : overlapping.subList(0, Math.min(MAX_LISTED, overlapping.size()))) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("sessionId", other.sessionId().toString());
            entry.put("stationId", other.stationId());
            entry.put("startedAt", other.startedAt().toString());
            entry.put("stoppedAt", other.stoppedAt().toString());
            others.add(entry);
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("idTag", fact.idTag());
        detail.put("stationId", fact.stationId());
        detail.put("startedAt", fact.startedAt().toString());
        detail.put("stoppedAt", fact.stoppedAt().toString());
        detail.put("otherSessionCount", overlapping.size());
        detail.put("otherSessions", others);
        return List.of(new Finding(NAME, Severity.HIGH, fact.sessionId(), detail));
    }
}
