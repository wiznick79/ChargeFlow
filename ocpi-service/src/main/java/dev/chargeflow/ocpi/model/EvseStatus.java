package dev.chargeflow.ocpi.model;

/** OCPI 2.2.1 {@code Status} of an EVSE. */
public enum EvseStatus {
    AVAILABLE,
    BLOCKED,
    CHARGING,
    INOPERATIVE,
    OUTOFORDER,
    PLANNED,
    REMOVED,
    RESERVED,
    UNKNOWN
}
