package dev.chargeflow.common.ocpp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.chargeflow.common.json.ChargeFlowJson;

import static dev.chargeflow.common.ocpp.OcppErrorCode.FORMATION_VIOLATION;

/** Converts between OCPP-J text frames and {@link OcppFrame}. Hand written on purpose. */
public final class OcppFrameCodec {

    /** OCPP 1.6J: a unique id is a string of at most 36 characters. */
    static final int MAX_UNIQUE_ID_LENGTH = 36;

    private static final ObjectMapper MAPPER = ChargeFlowJson.mapper();

    /**
     * @throws OcppProtocolException if the text is not a well-formed frame. The exception carries
     *                               the unique id when it could be determined.
     */
    public static OcppFrame parse(String text) {
        JsonNode root;
        try {
            root = MAPPER.readTree(text);
        } catch (JsonProcessingException e) {
            throw new OcppProtocolException(FORMATION_VIOLATION, "Frame is not valid JSON");
        }
        if (root == null || !root.isArray()) {
            throw new OcppProtocolException(FORMATION_VIOLATION, "Frame must be a JSON array");
        }
        if (root.size() < 3) {
            throw new OcppProtocolException(FORMATION_VIOLATION, "Frame has too few elements");
        }

        String uniqueId = root.get(1).isTextual() ? root.get(1).textValue() : null;
        if (uniqueId == null || uniqueId.isEmpty() || uniqueId.length() > MAX_UNIQUE_ID_LENGTH) {
            throw new OcppProtocolException(FORMATION_VIOLATION,
                    "Unique id must be a non-empty string of at most " + MAX_UNIQUE_ID_LENGTH + " characters");
        }
        if (!root.get(0).isInt()) {
            throw new OcppProtocolException(uniqueId, FORMATION_VIOLATION, "Message type must be an integer");
        }

        return switch (root.get(0).intValue()) {
            case OcppFrame.CALL -> parseCall(uniqueId, root);
            case OcppFrame.CALL_RESULT -> parseCallResult(uniqueId, root);
            case OcppFrame.CALL_ERROR -> parseCallError(uniqueId, root);
            default -> throw new OcppProtocolException(uniqueId, FORMATION_VIOLATION,
                    "Unknown message type " + root.get(0).intValue());
        };
    }

    public static String serialize(OcppFrame frame) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        switch (frame) {
            case OcppFrame.Call c -> array.add(OcppFrame.CALL).add(c.uniqueId()).add(c.action()).add(c.payload());
            case OcppFrame.CallResult r -> array.add(OcppFrame.CALL_RESULT).add(r.uniqueId()).add(r.payload());
            case OcppFrame.CallError e -> array.add(OcppFrame.CALL_ERROR).add(e.uniqueId())
                    .add(e.code().wireName()).add(e.description()).add(e.details());
        }
        return array.toString();
    }

    private static OcppFrame.Call parseCall(String uniqueId, JsonNode root) {
        if (root.size() != 4) {
            throw new OcppProtocolException(uniqueId, FORMATION_VIOLATION, "CALL must have 4 elements");
        }
        JsonNode action = root.get(2);
        if (!action.isTextual() || action.textValue().isBlank()) {
            throw new OcppProtocolException(uniqueId, FORMATION_VIOLATION, "CALL action must be a non-empty string");
        }
        JsonNode payload = root.get(3);
        if (!payload.isObject()) {
            throw new OcppProtocolException(uniqueId, FORMATION_VIOLATION, "CALL payload must be a JSON object");
        }
        return new OcppFrame.Call(uniqueId, action.textValue(), payload);
    }

    private static OcppFrame.CallResult parseCallResult(String uniqueId, JsonNode root) {
        if (root.size() != 3) {
            throw new OcppProtocolException(uniqueId, FORMATION_VIOLATION, "CALLRESULT must have 3 elements");
        }
        if (!root.get(2).isObject()) {
            throw new OcppProtocolException(uniqueId, FORMATION_VIOLATION, "CALLRESULT payload must be a JSON object");
        }
        return new OcppFrame.CallResult(uniqueId, root.get(2));
    }

    private static OcppFrame.CallError parseCallError(String uniqueId, JsonNode root) {
        if (root.size() != 5) {
            throw new OcppProtocolException(uniqueId, FORMATION_VIOLATION, "CALLERROR must have 5 elements");
        }
        JsonNode code = root.get(2);
        JsonNode description = root.get(3);
        JsonNode details = root.get(4);
        if (!code.isTextual() || !description.isTextual()) {
            throw new OcppProtocolException(uniqueId, FORMATION_VIOLATION,
                    "CALLERROR code and description must be strings");
        }
        return new OcppFrame.CallError(uniqueId, OcppErrorCode.fromWireName(code.textValue()),
                description.textValue(), details.isObject() ? details : JsonNodeFactory.instance.objectNode());
    }

    private OcppFrameCodec() {
    }
}
