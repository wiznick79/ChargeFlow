package dev.chargeflow.anomaly.explain;

import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.SessionFact;

import java.util.Optional;

/**
 * Turns a finding into a short plain-language hint for a human (ADR 0014). Best effort and advisory:
 * an empty result means "no explanation", never an error, and the text is never read by a rule.
 */
public interface AnomalyExplainer {

    Optional<String> explain(Finding finding, SessionFact fact);
}
