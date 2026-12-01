package dev.chargeflow.anomaly.domain;

public enum Severity {
    /** Cannot happen in normal operation: a measurement or identity is wrong. */
    HIGH,
    /** Odd and worth a look, with an innocent explanation possible. */
    MEDIUM
}
