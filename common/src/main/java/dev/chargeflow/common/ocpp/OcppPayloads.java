package dev.chargeflow.common.ocpp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import dev.chargeflow.common.json.ChargeFlowJson;
import dev.chargeflow.common.ocpp.message.OcppRequest;

/** Binds and validates OCPP payloads; every failure is an {@link OcppProtocolException}. */
public final class OcppPayloads {

    private static final ObjectMapper MAPPER = ChargeFlowJson.mapper();

    /** Binds the payload to {@code type} and runs its validation. */
    public static <T extends OcppRequest> T read(JsonNode payload, Class<T> type) {
        T request;
        try {
            request = MAPPER.treeToValue(payload, type);
        } catch (MismatchedInputException e) {
            throw new OcppProtocolException(OcppErrorCode.TYPE_CONSTRAINT_VIOLATION, describe(e));
        } catch (JsonProcessingException e) {
            throw new OcppProtocolException(OcppErrorCode.FORMATION_VIOLATION, "Malformed payload");
        }
        request.validate();
        return request;
    }

    public static JsonNode toJson(Object payload) {
        return MAPPER.valueToTree(payload);
    }

    private static String describe(JsonMappingException e) {
        String path = e.getPath().isEmpty() ? "payload" : e.getPath().stream()
                .map(ref -> ref.getFieldName() != null ? ref.getFieldName() : "[" + ref.getIndex() + "]")
                .reduce((a, b) -> a + "." + b).orElse("payload");
        return "Invalid value type at " + path;
    }

    private OcppPayloads() {
    }
}
