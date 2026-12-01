package dev.chargeflow.gateway.ws;

import dev.chargeflow.gateway.ocpp.StationSecretStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class StationHandshakeInterceptorTest {

    private static final String PATTERN = "CF-[0-9]{3,}";
    private static final String SECRET = "s3cr3t-value";

    private final Map<String, String> stored = new HashMap<>();
    private final StationSecretStore store = id -> Optional.ofNullable(stored.get(id));

    private final MockHttpServletResponse servletResponse = new MockHttpServletResponse();
    private final Map<String, Object> attributes = new HashMap<>();

    StationHandshakeInterceptorTest() {
        stored.put("CF-001", sha256Hex(SECRET));
    }

    private static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private boolean handshake(boolean authEnabled, String stationId, String authorization) {
        var interceptor = new StationHandshakeInterceptor(PATTERN, authEnabled, store);
        var servletRequest = new MockHttpServletRequest("GET", "/ocpp/" + stationId);
        servletRequest.addHeader("Sec-WebSocket-Protocol", "ocpp1.6");
        if (authorization != null) {
            servletRequest.addHeader("Authorization", authorization);
        }
        var response = new ServletServerHttpResponse(servletResponse);
        boolean proceed = interceptor.beforeHandshake(new ServletServerHttpRequest(servletRequest), response,
                null, attributes);
        try {
            response.flush(); // Spring closes the response after a refused handshake, which writes the headers
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return proceed;
    }

    private void assertUnauthorized() {
        assertThat(servletResponse.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED.value());
        assertThat(servletResponse.getHeader("WWW-Authenticate")).isEqualTo("Basic realm=\"ocpp\"");
    }

    @Test
    void missingAuthorizationHeaderIsRejected() {
        assertThat(handshake(true, "CF-001", null)).isFalse();
        assertUnauthorized();
    }

    @Test
    void nonBasicSchemeIsRejected() {
        assertThat(handshake(true, "CF-001", "Bearer abc")).isFalse();
        assertUnauthorized();
    }

    @Test
    void wrongSecretIsRejected() {
        assertThat(handshake(true, "CF-001", basic("CF-001", "wrong"))).isFalse();
        assertUnauthorized();
    }

    @Test
    void usernameDifferentFromPathStationIdIsRejected() {
        stored.put("CF-002", sha256Hex(SECRET));
        assertThat(handshake(true, "CF-001", basic("CF-002", SECRET))).isFalse();
        assertUnauthorized();
    }

    @Test
    void stationWithoutStoredSecretIsUnauthorizedNotNotFound() {
        assertThat(handshake(true, "CF-777", basic("CF-777", SECRET))).isFalse();
        assertUnauthorized();
    }

    @Test
    void malformedBase64IsUnauthorizedNotAnError() {
        assertThat(handshake(true, "CF-001", "Basic !!!not-base64!!!")).isFalse();
        assertUnauthorized();
    }

    @Test
    void credentialWithoutColonIsRejected() {
        String header = "Basic " + Base64.getEncoder().encodeToString("CF-001".getBytes(StandardCharsets.UTF_8));
        assertThat(handshake(true, "CF-001", header)).isFalse();
        assertUnauthorized();
    }

    @Test
    void correctCredentialsPass() {
        assertThat(handshake(true, "CF-001", basic("CF-001", SECRET))).isTrue();
        assertThat(attributes).containsEntry(StationHandshakeInterceptor.STATION_ID_ATTRIBUTE, "CF-001");
    }

    @Test
    void secretMayContainColons() {
        stored.put("CF-001", sha256Hex("a:b:c"));
        assertThat(handshake(true, "CF-001", basic("CF-001", "a:b:c"))).isTrue();
    }

    @Test
    void disabledPassesWithoutHeader() {
        assertThat(handshake(false, "CF-001", null)).isTrue();
    }

    @Test
    void unknownStationIdIsStillNotFoundWhenEnabled() {
        assertThat(handshake(true, "UNKNOWN", null)).isFalse();
        assertThat(servletResponse.getStatus()).isEqualTo(HttpStatus.NOT_FOUND.value());
    }

    @Test
    void missingSubprotocolIsStillBadRequestWhenEnabled() {
        var interceptor = new StationHandshakeInterceptor(PATTERN, true, store);
        var servletRequest = new MockHttpServletRequest("GET", "/ocpp/CF-001");
        servletRequest.addHeader("Authorization", basic("CF-001", SECRET));
        boolean ok = interceptor.beforeHandshake(new ServletServerHttpRequest(servletRequest),
                new ServletServerHttpResponse(servletResponse), null, attributes);
        assertThat(ok).isFalse();
        assertThat(servletResponse.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST.value());
    }
}
