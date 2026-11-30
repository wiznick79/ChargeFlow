package dev.chargeflow.common.ocpp;

import java.util.Arrays;

/** CALLERROR error codes defined by OCPP 1.6J (section 4.2.3). */
public enum OcppErrorCode {
    NOT_IMPLEMENTED("NotImplemented"),
    NOT_SUPPORTED("NotSupported"),
    INTERNAL_ERROR("InternalError"),
    PROTOCOL_ERROR("ProtocolError"),
    SECURITY_ERROR("SecurityError"),
    FORMATION_VIOLATION("FormationViolation"),
    PROPERTY_CONSTRAINT_VIOLATION("PropertyConstraintViolation"),
    OCCURRENCE_CONSTRAINT_VIOLATION("OccurrenceConstraintViolation"),
    TYPE_CONSTRAINT_VIOLATION("TypeConstraintViolation"),
    GENERIC_ERROR("GenericError");

    private final String wireName;

    OcppErrorCode(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    /** Unknown codes map to {@link #GENERIC_ERROR} rather than failing the parse. */
    public static OcppErrorCode fromWireName(String name) {
        return Arrays.stream(values())
                .filter(c -> c.wireName.equals(name))
                .findFirst()
                .orElse(GENERIC_ERROR);
    }
}
