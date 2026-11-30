package dev.chargeflow.common.ocpp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OcppFrameCodecTest {

    @Test
    void parsesCall() {
        OcppFrame frame = OcppFrameCodec.parse("""
                [2,"19223201","BootNotification",{"chargePointVendor":"VendorX","chargePointModel":"SingleSocketCharger"}]""");

        assertThat(frame).isInstanceOfSatisfying(OcppFrame.Call.class, call -> {
            assertThat(call.uniqueId()).isEqualTo("19223201");
            assertThat(call.action()).isEqualTo("BootNotification");
            assertThat(call.payload().get("chargePointVendor").asText()).isEqualTo("VendorX");
        });
    }

    @Test
    void parsesCallResult() {
        OcppFrame frame = OcppFrameCodec.parse("[3,\"abc\",{\"currentTime\":\"2026-01-01T00:00:00Z\"}]");

        assertThat(frame).isInstanceOfSatisfying(OcppFrame.CallResult.class, result -> {
            assertThat(result.uniqueId()).isEqualTo("abc");
            assertThat(result.payload().get("currentTime").asText()).isEqualTo("2026-01-01T00:00:00Z");
        });
    }

    @Test
    void parsesCallError() {
        OcppFrame frame = OcppFrameCodec.parse("[4,\"abc\",\"NotImplemented\",\"nope\",{}]");

        assertThat(frame).isInstanceOfSatisfying(OcppFrame.CallError.class, error -> {
            assertThat(error.code()).isEqualTo(OcppErrorCode.NOT_IMPLEMENTED);
            assertThat(error.description()).isEqualTo("nope");
        });
    }

    @Test
    void unknownErrorCodeBecomesGenericError() {
        OcppFrame frame = OcppFrameCodec.parse("[4,\"abc\",\"Whatever\",\"\",{}]");

        assertThat(((OcppFrame.CallError) frame).code()).isEqualTo(OcppErrorCode.GENERIC_ERROR);
    }

    @Test
    void serializedFramesParseBackToTheSameFrame() {
        var payload = OcppPayloads.toJson(java.util.Map.of("status", "Accepted"));
        OcppFrame[] frames = {
                new OcppFrame.Call("u1", "Heartbeat", payload),
                new OcppFrame.CallResult("u2", payload),
                new OcppFrame.CallError("u3", OcppErrorCode.INTERNAL_ERROR, "boom", payload)
        };
        for (OcppFrame frame : frames) {
            assertThat(OcppFrameCodec.parse(OcppFrameCodec.serialize(frame))).isEqualTo(frame);
        }
    }

    @Test
    void serializesCallAsFourElementArray() {
        String text = OcppFrameCodec.serialize(
                new OcppFrame.Call("u1", "Heartbeat", OcppPayloads.toJson(new java.util.HashMap<>())));

        assertThat(text).isEqualTo("[2,\"u1\",\"Heartbeat\",{}]");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "not json",
            "{}",
            "[]",
            "[2]",
            "[2,\"id\"]",
            "[\"2\",\"id\",\"Heartbeat\",{}]",
            "[9,\"id\",\"Heartbeat\",{}]"
    })
    void malformedFramesAreRejectedAsFormationViolation(String text) {
        assertThatThrownBy(() -> OcppFrameCodec.parse(text))
                .isInstanceOfSatisfying(OcppProtocolException.class,
                        e -> assertThat(e.code()).isEqualTo(OcppErrorCode.FORMATION_VIOLATION));
    }

    @Test
    void errorCarriesUniqueIdWhenItCouldBeRead() {
        assertThatThrownBy(() -> OcppFrameCodec.parse("[2,\"id-7\",\"Heartbeat\",\"not-an-object\"]"))
                .isInstanceOfSatisfying(OcppProtocolException.class, e -> {
                    assertThat(e.uniqueIdOrUnknown()).isEqualTo("id-7");
                    assertThat(e.toFrame().code()).isEqualTo(OcppErrorCode.FORMATION_VIOLATION);
                });
    }

    @Test
    void errorUsesMinusOneWhenIdIsUnknown() {
        assertThatThrownBy(() -> OcppFrameCodec.parse("garbage"))
                .isInstanceOfSatisfying(OcppProtocolException.class,
                        e -> assertThat(e.uniqueIdOrUnknown()).isEqualTo("-1"));
    }

    @Test
    void rejectsOverlongUniqueId() {
        String id = "x".repeat(37);
        assertThatThrownBy(() -> OcppFrameCodec.parse("[2,\"" + id + "\",\"Heartbeat\",{}]"))
                .isInstanceOf(OcppProtocolException.class);
    }
}
