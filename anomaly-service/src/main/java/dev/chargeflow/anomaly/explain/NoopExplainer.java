package dev.chargeflow.anomaly.explain;

import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.SessionFact;

import java.util.Optional;

/** The default: explanations are off, nothing is sent anywhere. */
public class NoopExplainer implements AnomalyExplainer {

    @Override
    public Optional<String> explain(Finding finding, SessionFact fact) {
        return Optional.empty();
    }
}
