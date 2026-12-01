package dev.chargeflow.ocpi.model;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * The OCPI 2.2.1 response envelope. Every answer of this service, errors and 401 included, has this
 * shape; {@code data} is left out when there is none.
 */
public record OcpiResponse<T>(T data, int statusCode, String statusMessage, Instant timestamp) {

    public static final int SUCCESS = 1000;
    public static final int CLIENT_ERROR = 2000;
    public static final int INVALID_PARAMETERS = 2001;
    public static final int UNKNOWN_LOCATION = 2003;
    public static final int SERVER_ERROR = 3000;

    public static <T> OcpiResponse<T> success(T data) {
        return new OcpiResponse<>(data, SUCCESS, "Success", now());
    }

    public static OcpiResponse<Void> error(int statusCode, String message) {
        return new OcpiResponse<>(null, statusCode, message, now());
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS);
    }
}
