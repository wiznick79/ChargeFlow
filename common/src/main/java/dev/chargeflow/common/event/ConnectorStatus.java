package dev.chargeflow.common.event;

/** OCPP 1.6 charge point status values supported in Phase 1. */
public enum ConnectorStatus {
    AVAILABLE,
    PREPARING,
    CHARGING,
    FINISHING,
    UNAVAILABLE,
    FAULTED
}
