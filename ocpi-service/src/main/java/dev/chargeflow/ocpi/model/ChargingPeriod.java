package dev.chargeflow.ocpi.model;

import java.time.Instant;
import java.util.List;

/** OCPI {@code ChargingPeriod}. */
public record ChargingPeriod(Instant startDateTime, List<CdrDimension> dimensions) {
}
