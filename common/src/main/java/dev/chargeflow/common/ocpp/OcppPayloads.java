package dev.chargeflow.common.ocpp;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.exc.MismatchedInputException;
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
        } catch (JacksonException e) {
            throw new OcppProtocolException(OcppErrorCode.FORMATION_VIOLATION, "Malformed payload");
        }
        request.validate();
        return request;
    }

    public static JsonNode toJson(Object payload) {
        return MAPPER.valueToTree(payload);
    }

    private static String describe(DatabindException e) {
        String path = e.getPath().isEmpty() ? "payload" : e.getPath().stream()
                .map(ref -> ref.getPropertyName() != null ? ref.getPropertyName() : "[" + ref.getIndex() + "]")
                .reduce((a, b) -> a + "." + b).orElse("payload");
        return "Invalid value type at " + path;
    }

    private OcppPayloads() {
    }
}
