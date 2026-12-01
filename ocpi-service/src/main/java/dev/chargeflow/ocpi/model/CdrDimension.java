package dev.chargeflow.ocpi.model;

import java.math.BigDecimal;

/** OCPI {@code CdrDimension}: {@code ENERGY} in kWh, {@code TIME} and {@code PARKING_TIME} in hours. */
public record CdrDimension(String type, BigDecimal volume) {
}
