package dev.chargeflow.ocpi.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Locale;

/**
 * This party's OCPI identity and the connector data that OCPP 1.6 does not report.
 *
 * @param countryCode ISO 3166-1 alpha-2 country of this CPO (OCPI {@code country_code})
 * @param partyId     three-character party id of this CPO (OCPI {@code party_id})
 * @param baseUrl     public base URL for the URLs in responses (versions, endpoints, {@code Link});
 *                    empty = taken from the request
 * @param connector   what every connector is assumed to be; OCPP 1.6 StatusNotification carries none of it
 */
@ConfigurationProperties("chargeflow.ocpi")
public record OcpiProperties(
        @DefaultValue("DE") String countryCode,
        @DefaultValue("CFL") String partyId,
        @DefaultValue("") String baseUrl,
        @DefaultValue ConnectorDefaults connector) {

    public record ConnectorDefaults(
            @DefaultValue("IEC_62196_T2") String standard,
            @DefaultValue("SOCKET") String format,
            @DefaultValue("AC_3_PHASE") String powerType,
            @DefaultValue("400") int maxVoltage,
            @DefaultValue("32") int maxAmperage) {
    }

    public OcpiProperties {
        if (countryCode == null || !countryCode.matches("[A-Za-z]{2}")) {
            throw new IllegalArgumentException("chargeflow.ocpi.country-code must be two letters (ISO 3166-1 alpha-2)");
        }
        if (partyId == null || !partyId.matches("[A-Za-z0-9]{3}")) {
            throw new IllegalArgumentException("chargeflow.ocpi.party-id must be three letters or digits");
        }
        countryCode = countryCode.toUpperCase(Locale.ROOT);
        partyId = partyId.toUpperCase(Locale.ROOT);
        baseUrl = baseUrl == null ? "" : baseUrl.strip().replaceAll("/+$", "");
        if (connector == null) {
            connector = new ConnectorDefaults("IEC_62196_T2", "SOCKET", "AC_3_PHASE", 400, 32);
        }
    }
}
