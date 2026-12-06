package dev.chargeflow.gateway.ws;

import dev.chargeflow.gateway.ocpp.StationSecretStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Identifies the station by the id in the URL path ({@code /ocpp/{stationId}}) and requires the
 * {@code ocpp1.6} subprotocol. Unknown stations get 404, missing subprotocol 400.
 *
 * <p>With station authentication enabled (OCPP security profile 1) the station must also present
 * HTTP Basic credentials: username = the station id in the path, password = its secret, checked
 * against the SHA-256 kept in the {@link StationSecretStore}. Every failure is 401 with
 * {@code WWW-Authenticate: Basic realm="ocpp"}, including a station that has no secret.
 */
public class StationHandshakeInterceptor implements HandshakeInterceptor {

    public static final String STATION_ID_ATTRIBUTE = "stationId";
    public static final String SUBPROTOCOL = "ocpp1.6";

    private static final Logger log = LoggerFactory.getLogger(StationHandshakeInterceptor.class);
    private static final String BASIC_PREFIX = "Basic ";

    private final Pattern knownStationPattern;
    private final boolean authEnabled;
    private final StationSecretStore secrets;

    public StationHandshakeInterceptor(String stationIdPattern, boolean authEnabled, StationSecretStore secrets) {
        this.knownStationPattern = Pattern.compile(stationIdPattern);
        this.authEnabled = authEnabled;
        this.secrets = secrets;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        String path = request.getURI().getPath();
        String stationId = path.substring(path.lastIndexOf('/') + 1);

        if (!knownStationPattern.matcher(stationId).matches()) {
            log.warn("Rejected connection from unknown station '{}'", LogSafe.of(stationId));
            response.setStatusCode(HttpStatus.NOT_FOUND);
            return false;
        }
        List<String> requested = request.getHeaders().get("Sec-WebSocket-Protocol");
        boolean supportsOcpp16 = requested != null && requested.stream()
                .flatMap(h -> java.util.Arrays.stream(h.split(",")))
                .anyMatch(p -> SUBPROTOCOL.equals(p.trim()));
        if (!supportsOcpp16) {
            log.warn("Rejected station '{}': subprotocol {} not requested", stationId, SUBPROTOCOL);
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }
        if (authEnabled && !authenticated(request, stationId)) {
            log.warn("Rejected station '{}': missing or invalid credentials", stationId);
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            response.getHeaders().set("WWW-Authenticate", "Basic realm=\"ocpp\"");
            return false;
        }
        attributes.put(STATION_ID_ATTRIBUTE, stationId);
        return true;
    }

    private boolean authenticated(ServerHttpRequest request, String stationId) {
        String header = request.getHeaders().getFirst("Authorization");
        if (header == null || !header.regionMatches(true, 0, BASIC_PREFIX, 0, BASIC_PREFIX.length())) {
            return false;
        }
        String decoded;
        try {
            decoded = new String(Base64.getDecoder().decode(header.substring(BASIC_PREFIX.length()).trim()),
                    StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
        int colon = decoded.indexOf(':');
        if (colon < 0 || !stationId.equals(decoded.substring(0, colon))) {
            return false;
        }
        String presented = sha256Hex(decoded.substring(colon + 1));
        // Fixed-length hex strings compared in constant time. Without a stored secret, compare
        // against a dummy so the response time does not tell which stations have one.
        String expected = secrets.sha256(stationId).orElse(null);
        boolean equal = MessageDigest.isEqual(presented.getBytes(StandardCharsets.US_ASCII),
                (expected == null ? "0".repeat(64) : expected).getBytes(StandardCharsets.US_ASCII));
        return equal && expected != null;
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler handler, Exception exception) {
        // nothing to do
    }
}
