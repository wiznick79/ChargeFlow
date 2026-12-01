package dev.chargeflow.ocpi.mapping;

import dev.chargeflow.ocpi.config.OcpiProperties;
import dev.chargeflow.ocpi.model.Cdr;
import dev.chargeflow.ocpi.model.CdrDimension;
import dev.chargeflow.ocpi.query.CdrRow;
import dev.chargeflow.ocpi.query.LocationRow;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CdrMapperTest {

    static final OcpiProperties PROPERTIES = new OcpiProperties("NL", "CFL", "",
            new OcpiProperties.ConnectorDefaults("IEC_62196_T2", "SOCKET", "AC_3_PHASE", 400, 32));
    static final CdrMapper MAPPER = new CdrMapper(PROPERTIES);

    static final UUID CDR_ID = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    static final UUID SESSION_ID = UUID.fromString("bbbbbbbb-0000-0000-0000-000000000001");
    static final LocationRow LOCATION = new LocationRow("CF-001", "Depot North", "Beispielweg 1", "Berlin", "10115",
            "DEU", new BigDecimal("52.520008"), new BigDecimal("13.404954"), "Europe/Berlin",
            Instant.parse("2026-01-01T00:00:00Z"));

    static CdrRow row(long energyWh, String start, String stop, String amount, int idleMinutes) {
        return new CdrRow(CDR_ID, SESSION_ID, "CF-001", 2, "CARD-001", Instant.parse(start), Instant.parse(stop),
                energyWh, idleMinutes, new BigDecimal("2.5"), new BigDecimal("1"), new BigDecimal("0"),
                new BigDecimal(amount), "EUR", Instant.parse("2026-03-01T11:30:05.123456Z"));
    }

    static Cdr map(CdrRow row) {
        return MAPPER.toCdr(row, LOCATION);
    }

    @Test
    void energyIsKilowattHoursWithThreeDecimals() {
        Cdr cdr = map(row(12_345, "2026-03-01T10:00:00Z", "2026-03-01T11:30:00Z", "3.5", 0));
        assertThat(cdr.totalEnergy()).isEqualTo(new BigDecimal("12.345"));
    }

    @Test
    void timeIsHoursWithFourDecimals() {
        Cdr cdr = map(row(12_345, "2026-03-01T10:00:00Z", "2026-03-01T11:30:00Z", "3.5", 0));
        assertThat(cdr.totalTime()).isEqualTo(new BigDecimal("1.5000"));
        assertThat(map(row(1, "2026-03-01T10:00:00Z", "2026-03-01T10:20:00Z", "1", 0)).totalTime())
                .isEqualTo(new BigDecimal("0.3333"));
    }

    @Test
    void totalCostIsTheStoredAmountWithScaleTwoInTheCdrCurrency() {
        Cdr cdr = map(row(12_345, "2026-03-01T10:00:00Z", "2026-03-01T11:30:00Z", "3.5", 0));
        assertThat(cdr.totalCost().exclVat()).isEqualTo(new BigDecimal("3.50"));
        assertThat(cdr.currency()).isEqualTo("EUR");
        assertThat(cdr.totalEnergyCost().exclVat()).isEqualTo(new BigDecimal("2.50"));
        assertThat(cdr.totalFixedCost().exclVat()).isEqualTo(new BigDecimal("1.00"));
    }

    @Test
    void tokenComesFromTheIdTagAndIsAWhitelistAuthorization() {
        Cdr cdr = map(row(12_345, "2026-03-01T10:00:00Z", "2026-03-01T11:30:00Z", "3.5", 0));
        assertThat(cdr.cdrToken().uid()).isEqualTo("CARD-001");
        assertThat(cdr.cdrToken().contractId()).isEqualTo("CARD-001");
        assertThat(cdr.cdrToken().type()).isEqualTo("RFID");
        assertThat(cdr.cdrToken().countryCode()).isEqualTo("NL");
        assertThat(cdr.cdrToken().partyId()).isEqualTo("CFL");
        assertThat(cdr.authMethod()).isEqualTo("WHITELIST");
    }

    @Test
    void partyComesFromTheProperties() {
        Cdr cdr = map(row(12_345, "2026-03-01T10:00:00Z", "2026-03-01T11:30:00Z", "3.5", 0));
        assertThat(cdr.countryCode()).isEqualTo("NL");
        assertThat(cdr.partyId()).isEqualTo("CFL");
        assertThat(cdr.id()).isEqualTo(CDR_ID.toString());
        assertThat(cdr.sessionId()).isEqualTo(SESSION_ID.toString());
    }

    @Test
    void locationEvseAndConnectorComeFromTheStationRowAndConnectorDefaults() {
        var location = map(row(12_345, "2026-03-01T10:00:00Z", "2026-03-01T11:30:00Z", "3.5", 0)).cdrLocation();
        assertThat(location.id()).isEqualTo("CF-001");
        assertThat(location.address()).isEqualTo("Beispielweg 1");
        assertThat(location.country()).isEqualTo("DEU");
        assertThat(location.coordinates().latitude()).isEqualTo("52.520008");
        assertThat(location.coordinates().longitude()).isEqualTo("13.404954");
        assertThat(location.evseUid()).isEqualTo("CF-001-2");
        assertThat(location.evseId()).isEqualTo("NL*CFL*ECF*001*2");
        assertThat(location.connectorId()).isEqualTo("1");
        assertThat(location.connectorStandard()).isEqualTo("IEC_62196_T2");
        assertThat(location.connectorFormat()).isEqualTo("SOCKET");
        assertThat(location.connectorPowerType()).isEqualTo("AC_3_PHASE");
    }

    @Test
    void oneChargingPeriodWithEnergyTimeAndParking() {
        Cdr cdr = map(row(12_345, "2026-03-01T10:00:00Z", "2026-03-01T11:30:00Z", "3.5", 15));
        assertThat(cdr.chargingPeriods()).singleElement().satisfies(p -> {
            assertThat(p.startDateTime()).isEqualTo(Instant.parse("2026-03-01T10:00:00Z"));
            assertThat(p.dimensions()).extracting(CdrDimension::type).containsExactly("ENERGY", "TIME", "PARKING_TIME");
            assertThat(p.dimensions().get(0).volume()).isEqualTo(new BigDecimal("12.345"));
        });
        assertThat(cdr.totalParkingTime()).isEqualTo(new BigDecimal("0.2500"));
        assertThat(map(row(1, "2026-03-01T10:00:00Z", "2026-03-01T11:30:00Z", "1", 0)).chargingPeriods().get(0)
                .dimensions()).extracting(CdrDimension::type).containsExactly("ENERGY", "TIME");
    }

    @Test
    void lastUpdatedIsTheCreationTimeInWholeSeconds() {
        Cdr cdr = map(row(12_345, "2026-03-01T10:00:00Z", "2026-03-01T11:30:00Z", "3.5", 0));
        assertThat(cdr.lastUpdated()).isEqualTo(Instant.parse("2026-03-01T11:30:05Z"));
        assertThat(cdr.startDateTime()).isEqualTo(Instant.parse("2026-03-01T10:00:00Z"));
        assertThat(cdr.endDateTime()).isEqualTo(Instant.parse("2026-03-01T11:30:00Z"));
    }
}
