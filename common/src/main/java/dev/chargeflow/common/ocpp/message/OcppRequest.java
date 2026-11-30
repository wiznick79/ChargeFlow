package dev.chargeflow.common.ocpp.message;

import dev.chargeflow.common.ocpp.OcppErrorCode;
import dev.chargeflow.common.ocpp.OcppProtocolException;

/** A station-to-backend request payload that knows how to validate itself. */
public interface OcppRequest {

    /** @throws OcppProtocolException if the payload violates the OCPP 1.6J schema subset we accept */
    void validate();

    /** OCPP CiString20Type: at most 20 characters. */
    int CI_STRING_20 = 20;

    static void require(boolean condition, OcppErrorCode code, String message) {
        if (!condition) {
            throw new OcppProtocolException(code, message);
        }
    }

    static void requirePresent(Object value, String field) {
        require(value != null, OcppErrorCode.OCCURRENCE_CONSTRAINT_VIOLATION, field + " is required");
    }

    static void requireCiString(String value, String field, int maxLength) {
        requirePresent(value, field);
        require(!value.isBlank(), OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION, field + " must not be blank");
        require(value.length() <= maxLength, OcppErrorCode.PROPERTY_CONSTRAINT_VIOLATION,
                field + " must be at most " + maxLength + " characters");
    }
}
