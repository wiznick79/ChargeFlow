package dev.chargeflow.common.ocpp;

import com.fasterxml.jackson.databind.JsonNode;
import dev.chargeflow.common.event.ConnectorStatus;
import dev.chargeflow.common.json.ChargeFlowJson;
import dev.chargeflow.common.ocpp.message.AuthorizeRequest;
import dev.chargeflow.common.ocpp.message.BootNotificationRequest;
import dev.chargeflow.common.ocpp.message.MeterValuesRequest;
import dev.chargeflow.common.ocpp.message.StartTransactionRequest;
import dev.chargeflow.common.ocpp.message.StatusNotificationRequest;
import dev.chargeflow.common.ocpp.message.StopTransactionRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OcppPayloadsTest {

    private static JsonNode json(String text) {
        try {
            return ChargeFlowJson.mapper().readTree(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static OcppErrorCode codeOf(Runnable action) {
        try {
            action.run();
        } catch (OcppProtocolException e) {
            return e.code();
        }
        throw new AssertionError("expected OcppProtocolException");
    }

    @Test
    void readsBootNotification() {
        var request = OcppPayloads.read(
                json("{\"chargePointVendor\":\"Acme\",\"chargePointModel\":\"AC22\",\"firmwareVersion\":\"1.0\"}"),
                BootNotificationRequest.class);

        assertThat(request.chargePointVendor()).isEqualTo("Acme");
        assertThat(request.firmwareVersion()).isEqualTo("1.0");
    }

    @Test
    void missingRequiredFieldIsOccurrenceViolation() {
        assertThat(codeOf(() -> OcppPayloads.read(json("{\"chargePointVendor\":\"Acme\"}"),
                BootNotificationRequest.class)))
                .isEqualTo(OcppErrorCode.OCCURRENCE_CONSTRAINT_VIOLATION);
    }

    @Test
    void tooLongStringIsPropertyViolation() {
        String longTag = "x".repeat(21);
        assertThat(codeOf(() -> OcppPayloads.read(json("{\"idTag\":\"" + longTag + "\"}"), AuthorizeRequest.class)))
                .isEqualTo(OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION);
    }

    @Test
    void wrongJsonTypeIsTypeViolation() {
        assertThat(codeOf(() -> OcppPayloads.read(
                json("{\"idTag\":\"A\",\"connectorId\":\"one\",\"meterStart\":0,\"timestamp\":\"2026-01-01T00:00:00Z\"}"),
                StartTransactionRequest.class)))
                .isEqualTo(OcppErrorCode.TYPE_CONSTRAINT_VIOLATION);
    }

    @Test
    void connectorZeroCannotStartATransaction() {
        assertThat(codeOf(() -> OcppPayloads.read(
                json("{\"idTag\":\"A\",\"connectorId\":0,\"meterStart\":0,\"timestamp\":\"2026-01-01T00:00:00Z\"}"),
                StartTransactionRequest.class)))
                .isEqualTo(OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION);
    }

    @Test
    void stopTransactionIdTagAndReasonAreOptional() {
        var request = OcppPayloads.read(
                json("{\"transactionId\":5,\"meterStop\":2000,\"timestamp\":\"2026-01-01T00:00:00Z\"}"),
                StopTransactionRequest.class);

        assertThat(request.idTag()).isNull();
        assertThat(request.timestamp()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    void mapsSupportedStatusesAndRejectsOthers() {
        var ok = OcppPayloads.read(json("{\"connectorId\":1,\"errorCode\":\"NoError\",\"status\":\"Charging\"}"),
                StatusNotificationRequest.class);
        assertThat(ok.connectorStatus()).isEqualTo(ConnectorStatus.CHARGING);

        assertThat(codeOf(() -> OcppPayloads.read(
                json("{\"connectorId\":1,\"errorCode\":\"NoError\",\"status\":\"SuspendedEV\"}"),
                StatusNotificationRequest.class)))
                .isEqualTo(OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION);
    }

    @Test
    void statusWireNamesArePascalCase() {
        assertThat(StatusNotificationRequest.wireName(ConnectorStatus.AVAILABLE)).isEqualTo("Available");
        assertThat(StatusNotificationRequest.wireName(ConnectorStatus.FAULTED)).isEqualTo("Faulted");
    }

    @Test
    void meterValuesDefaultsToEnergyInWh() {
        var request = OcppPayloads.read(json("""
                {"connectorId":1,"transactionId":9,"meterValue":[
                  {"timestamp":"2026-01-01T10:00:00Z","sampledValue":[{"value":"1500"}]}]}"""),
                MeterValuesRequest.class);

        var reading = request.latestReading();

        assertThat(reading.energyWh()).isEqualTo(1500);
        assertThat(reading.powerW()).isNull();
        assertThat(reading.timestamp()).isEqualTo(Instant.parse("2026-01-01T10:00:00Z"));
    }

    @Test
    void meterValuesConvertsKilowattUnitsAndReadsPower() {
        var request = OcppPayloads.read(json("""
                {"connectorId":1,"meterValue":[{"timestamp":"2026-01-01T10:00:00Z","sampledValue":[
                  {"value":"1.5","measurand":"Energy.Active.Import.Register","unit":"kWh"},
                  {"value":"7.4","measurand":"Power.Active.Import","unit":"kW"}]}]}"""),
                MeterValuesRequest.class);

        var reading = request.latestReading();

        assertThat(reading.energyWh()).isEqualTo(1500);
        assertThat(reading.powerW()).isEqualTo(7400);
    }

    @Test
    void meterValuesPicksLatestEntryByTimestamp() {
        var request = OcppPayloads.read(json("""
                {"connectorId":1,"meterValue":[
                  {"timestamp":"2026-01-01T10:05:00Z","sampledValue":[{"value":"300"}]},
                  {"timestamp":"2026-01-01T10:00:00Z","sampledValue":[{"value":"100"}]}]}"""),
                MeterValuesRequest.class);

        assertThat(request.latestReading().energyWh()).isEqualTo(300);
    }

    @Test
    void meterValuesWithoutEnergySampleIsRejected() {
        var request = OcppPayloads.read(json("""
                {"connectorId":1,"meterValue":[{"timestamp":"2026-01-01T10:00:00Z","sampledValue":[
                  {"value":"7000","measurand":"Power.Active.Import"}]}]}"""),
                MeterValuesRequest.class);

        assertThatThrownBy(request::latestReading)
                .isInstanceOfSatisfying(OcppProtocolException.class,
                        e -> assertThat(e.code()).isEqualTo(OcppErrorCode.OCCURRENCE_CONSTRAINT_VIOLATION));
    }

    @Test
    void meterValuesRejectsNonNumericAndUnsupportedUnit() {
        var nonNumeric = OcppPayloads.read(json("""
                {"connectorId":1,"meterValue":[{"timestamp":"2026-01-01T10:00:00Z","sampledValue":[{"value":"abc"}]}]}"""),
                MeterValuesRequest.class);
        assertThat(codeOf(nonNumeric::latestReading)).isEqualTo(OcppErrorCode.TYPE_CONSTRAINT_VIOLATION);

        var badUnit = OcppPayloads.read(json("""
                {"connectorId":1,"meterValue":[{"timestamp":"2026-01-01T10:00:00Z","sampledValue":[
                  {"value":"1","unit":"Celsius"}]}]}"""),
                MeterValuesRequest.class);
        assertThat(codeOf(badUnit::latestReading)).isEqualTo(OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION);
    }
}
