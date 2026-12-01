package dev.chargeflow.ocpi.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** OCPI 2.2.1 {@code CDR} (the fields this service fills; optional ones are left out when null). */
public record Cdr(String countryCode, String partyId, String id, Instant startDateTime, Instant endDateTime,
                  String sessionId, CdrToken cdrToken, String authMethod, CdrLocation cdrLocation, String currency,
                  List<ChargingPeriod> chargingPeriods, Price totalCost, Price totalFixedCost,
                  BigDecimal totalEnergy, Price totalEnergyCost, BigDecimal totalTime, BigDecimal totalParkingTime,
                  Price totalParkingCost, Instant lastUpdated) {
}
