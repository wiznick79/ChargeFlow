package dev.chargeflow.ocpi.mapping;

import dev.chargeflow.ocpi.config.OcpiProperties;
import dev.chargeflow.ocpi.model.Cdr;
import dev.chargeflow.ocpi.model.CdrDimension;
import dev.chargeflow.ocpi.model.CdrLocation;
import dev.chargeflow.ocpi.model.CdrToken;
import dev.chargeflow.ocpi.model.ChargingPeriod;
import dev.chargeflow.ocpi.model.Price;
import dev.chargeflow.ocpi.query.CdrRow;
import dev.chargeflow.ocpi.query.LocationRow;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * A ChargeFlow CDR to an OCPI 2.2.1 CDR. Energy in kWh (scale 3), times in hours (scale 4), money with
 * scale 2 and without VAT. The card (id tag) is both token uid and contract id, authorized by whitelist
 * (the gateway checks the local card set, no eMSP is asked).
 */
public class CdrMapper {

    private static final BigDecimal SECONDS_PER_HOUR = BigDecimal.valueOf(3600);
    private static final BigDecimal MINUTES_PER_HOUR = BigDecimal.valueOf(60);

    private final OcpiProperties properties;

    public CdrMapper(OcpiProperties properties) {
        this.properties = properties;
    }

    public Cdr toCdr(CdrRow cdr, LocationRow location) {
        // OCPP 1.6 transactions always name their connector; 1 only if the session row is missing.
        int connectorId = cdr.connectorId() == null ? 1 : cdr.connectorId();
        BigDecimal energyKwh = BigDecimal.valueOf(cdr.energyWh()).movePointLeft(3).setScale(3, RoundingMode.UNNECESSARY);
        BigDecimal hours = BigDecimal.valueOf(Duration.between(cdr.startedAt(), cdr.stoppedAt()).toSeconds())
                .divide(SECONDS_PER_HOUR, 4, RoundingMode.HALF_UP);
        BigDecimal parkingHours = cdr.idleMinutes() > 0
                ? BigDecimal.valueOf(cdr.idleMinutes()).divide(MINUTES_PER_HOUR, 4, RoundingMode.HALF_UP) : null;

        List<CdrDimension> dimensions = new ArrayList<>(List.of(
                new CdrDimension("ENERGY", energyKwh), new CdrDimension("TIME", hours)));
        if (parkingHours != null) {
            dimensions.add(new CdrDimension("PARKING_TIME", parkingHours));
        }
        var defaults = properties.connector();
        var cdrLocation = new CdrLocation(location.stationId(), location.name(), location.address(), location.city(),
                location.postalCode(), location.country(), OcpiIds.coordinates(location.latitude(), location.longitude()),
                OcpiIds.evseUid(location.stationId(), connectorId),
                OcpiIds.evseId(properties, location.stationId(), connectorId), OcpiIds.CONNECTOR_ID,
                defaults.standard(), defaults.format(), defaults.powerType());
        var token = new CdrToken(properties.countryCode(), properties.partyId(), cdr.idTag(), "RFID", cdr.idTag());

        Instant start = seconds(cdr.startedAt());
        return new Cdr(properties.countryCode(), properties.partyId(), cdr.id().toString(), start,
                seconds(cdr.stoppedAt()), cdr.sessionId().toString(), token, "WHITELIST", cdrLocation,
                cdr.currency(), List.of(new ChargingPeriod(start, dimensions)), price(cdr.amount()),
                price(cdr.startFee()), energyKwh, price(cdr.energyAmount()), hours, parkingHours,
                parkingHours == null ? null : price(cdr.idleFee()), seconds(cdr.createdAt()));
    }

    private static Price price(BigDecimal amount) {
        return new Price(amount.setScale(2, RoundingMode.HALF_UP));
    }

    private static Instant seconds(Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS);
    }
}
