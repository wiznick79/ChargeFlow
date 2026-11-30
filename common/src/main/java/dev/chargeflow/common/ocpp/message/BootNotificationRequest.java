package dev.chargeflow.common.ocpp.message;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record BootNotificationRequest(
        String chargePointVendor,
        String chargePointModel,
        String firmwareVersion) implements OcppRequest {

    @Override
    public void validate() {
        OcppRequest.requireCiString(chargePointVendor, "chargePointVendor", OcppRequest.CI_STRING_20);
        OcppRequest.requireCiString(chargePointModel, "chargePointModel", OcppRequest.CI_STRING_20);
    }
}
