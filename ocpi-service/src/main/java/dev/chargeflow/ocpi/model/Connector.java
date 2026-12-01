package dev.chargeflow.ocpi.model;

import java.time.Instant;

/** OCPI {@code Connector}; standard, format and power type are OCPI enum names. */
public record Connector(String id, String standard, String format, String powerType, int maxVoltage,
                        int maxAmperage, Instant lastUpdated) {
}
