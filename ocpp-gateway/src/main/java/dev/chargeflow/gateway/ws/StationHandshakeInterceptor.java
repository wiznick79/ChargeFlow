package dev.chargeflow.gateway.ws;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Authenticates the station by the id in the URL path ({@code /ocpp/{stationId}}) and requires the
 * {@code ocpp1.6} subprotocol. Unknown stations get 404, missing subprotocol 400.
 */
public class StationHandshakeInterceptor implements HandshakeInterceptor {

    public static final String STATION_ID_ATTRIBUTE = "stationId";
    public static final String SUBPROTOCOL = "ocpp1.6";

    private static final Logger log = LoggerFactory.getLogger(StationHandshakeInterceptor.class);

    private final Pattern knownStationPattern;

    public StationHandshakeInterceptor(String stationIdPattern) {
        this.knownStationPattern = Pattern.compile(stationIdPattern);
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        String path = request.getURI().getPath();
        String stationId = path.substring(path.lastIndexOf('/') + 1);

        if (!knownStationPattern.matcher(stationId).matches()) {
            log.warn("Rejected connection from unknown station '{}'", stationId);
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
        attributes.put(STATION_ID_ATTRIBUTE, stationId);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler handler, Exception exception) {
        // nothing to do
    }
}
