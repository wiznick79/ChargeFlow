package dev.chargeflow.gateway.ocpp;

/** Known RFID cards. Phase 1 backs this with a Redis set (see ADR 0002). */
public interface CardRegistry {

    boolean isKnown(String idTag);
}
