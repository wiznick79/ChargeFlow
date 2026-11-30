package dev.chargeflow.common.ocpp.message;

public record AuthorizeRequest(String idTag) implements OcppRequest {

    @Override
    public void validate() {
        OcppRequest.requireCiString(idTag, "idTag", OcppRequest.CI_STRING_20);
    }
}
