package dev.chargeflow.common.ocpp;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The three OCPP-J frame types. On the wire each is a JSON array:
 * <pre>
 * [2, "uniqueId", "Action", {payload}]                       CALL
 * [3, "uniqueId", {payload}]                                  CALLRESULT
 * [4, "uniqueId", "errorCode", "description", {details}]      CALLERROR
 * </pre>
 */
public sealed interface OcppFrame {

    int CALL = 2;
    int CALL_RESULT = 3;
    int CALL_ERROR = 4;

    String uniqueId();

    record Call(String uniqueId, String action, JsonNode payload) implements OcppFrame {
    }

    record CallResult(String uniqueId, JsonNode payload) implements OcppFrame {
    }

    record CallError(String uniqueId, OcppErrorCode code, String description, JsonNode details)
            implements OcppFrame {
    }
}
