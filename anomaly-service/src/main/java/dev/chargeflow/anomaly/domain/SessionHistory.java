package dev.chargeflow.anomaly.domain;

import java.time.Instant;
import java.util.List;

/** The sessions seen so far, as far as the rules need them. */
public interface SessionHistory {

    /**
     * Sessions of one card whose interval {@code [startedAt, stoppedAt]} may intersect {@code [from, to]}
     * (touching counts here; a rule decides what it counts as an overlap). May include the session being
     * evaluated, if it was seen before: rules exclude it themselves.
     */
    List<SessionFact> sessionsOfCard(String idTag, Instant from, Instant to);
}
