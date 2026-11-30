package dev.chargeflow.common.ocpp;

/**
 * A violation of the OCPP protocol that is reported to the peer as a CALLERROR instead of
 * closing the connection. {@code uniqueId} is null when the offending frame had no usable id.
 */
public class OcppProtocolException extends RuntimeException {

    /** OCPP 1.6J: use this id when the id of the offending message cannot be determined. */
    public static final String UNKNOWN_UNIQUE_ID = "-1";

    private final String uniqueId;
    private final OcppErrorCode code;

    public OcppProtocolException(String uniqueId, OcppErrorCode code, String description) {
        super(description);
        this.uniqueId = uniqueId;
        this.code = code;
    }

    public OcppProtocolException(OcppErrorCode code, String description) {
        this(null, code, description);
    }

    /** The id to put in the CALLERROR (never null). */
    public String uniqueIdOrUnknown() {
        return uniqueId == null ? UNKNOWN_UNIQUE_ID : uniqueId;
    }

    public OcppErrorCode code() {
        return code;
    }

    /** Same error, attributed to the given message id (used after payload validation). */
    public OcppProtocolException withUniqueId(String id) {
        return new OcppProtocolException(id, code, getMessage());
    }

    public OcppFrame.CallError toFrame() {
        return new OcppFrame.CallError(uniqueIdOrUnknown(), code, getMessage(),
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode());
    }
}
