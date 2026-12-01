package dev.chargeflow.ocpi.mapping;

import dev.chargeflow.ocpi.config.OcpiProperties;
import dev.chargeflow.ocpi.model.GeoLocation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

/** Identifiers and formats shared by the Location and CDR mappings. */
final class OcpiIds {

    /** Every OCPP connector is one OCPI EVSE with exactly one connector, whose id is always "1". */
    static final String CONNECTOR_ID = "1";

    private OcpiIds() {
    }

    static String evseUid(String stationId, int connectorId) {
        return stationId + "-" + connectorId;
    }

    /** eMI3 EVSE id {@code <country>*<party>*E<station>*<connector>}; characters outside A-Z0-9 become '*'. */
    static String evseId(OcpiProperties properties, String stationId, int connectorId) {
        String station = stationId.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "*");
        return properties.countryCode() + "*" + properties.partyId() + "*E" + station + "*" + connectorId;
    }

    static GeoLocation coordinates(BigDecimal latitude, BigDecimal longitude) {
        return new GeoLocation(latitude.setScale(6, RoundingMode.HALF_UP).toPlainString(),
                longitude.setScale(6, RoundingMode.HALF_UP).toPlainString());
    }
}
