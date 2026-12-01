package dev.chargeflow.ocpi.mapping;

import dev.chargeflow.common.event.ConnectorStatus;
import dev.chargeflow.ocpi.model.EvseStatus;

/** OCPP 1.6 connector status to OCPI 2.2.1 EVSE status; the table and its reasons are in ADR 0012. */
public final class EvseStatusMapper {

    private EvseStatusMapper() {
    }

    public static EvseStatus of(ConnectorStatus status) {
        return switch (status) {
            case AVAILABLE -> EvseStatus.AVAILABLE;
            case PREPARING -> EvseStatus.BLOCKED;      // a car is plugged in, no energy yet
            case CHARGING, FINISHING -> EvseStatus.CHARGING;
            case UNAVAILABLE -> EvseStatus.INOPERATIVE;
            case FAULTED -> EvseStatus.OUTOFORDER;
        };
    }

    /** From the value in Redis; an offline station, or a missing or unknown value, is {@code UNKNOWN}. */
    public static EvseStatus fromLiveState(String stored, boolean online) {
        if (!online || stored == null) {
            return EvseStatus.UNKNOWN;
        }
        try {
            return of(ConnectorStatus.valueOf(stored));
        } catch (IllegalArgumentException unknown) {
            return EvseStatus.UNKNOWN;
        }
    }
}
