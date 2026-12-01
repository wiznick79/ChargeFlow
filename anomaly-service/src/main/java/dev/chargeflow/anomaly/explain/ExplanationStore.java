package dev.chargeflow.anomaly.explain;

import dev.chargeflow.anomaly.domain.Finding;

/** Where an explanation is written; implementations only ever fill an empty one. */
public interface ExplanationStore {

    void store(Finding finding, String explanation);
}
