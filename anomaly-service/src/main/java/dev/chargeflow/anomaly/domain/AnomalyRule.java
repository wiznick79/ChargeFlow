package dev.chargeflow.anomaly.domain;

import java.util.List;

/** A rule over one completed session, in the context of the sessions seen before. Pure: no I/O of its own. */
public interface AnomalyRule {

    /** Stable identifier, stored in {@code anomaly.rule}; part of the unique key (session, rule). */
    String name();

    List<Finding> evaluate(SessionFact fact, SessionHistory history);
}
