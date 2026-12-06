package dev.chargeflow.gateway.ws;

import dev.chargeflow.common.ocpp.OcppErrorCode;
import dev.chargeflow.common.ocpp.OcppFrame;
import dev.chargeflow.common.ocpp.OcppFrameCodec;
import dev.chargeflow.common.ocpp.OcppProtocolException;
import dev.chargeflow.gateway.kafka.EventPublisher;
import dev.chargeflow.gateway.ocpp.OcppRequestHandler;
import dev.chargeflow.gateway.redis.DedupeStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Per message: parse → (duplicate? replay the stored reply) → handle → publish to Kafka → reply.
 * Protocol problems are answered with CALLERROR and the connection stays open. Messages of one
 * connection are processed one at a time, which preserves per-station ordering.
 */
public class OcppWebSocketHandler extends TextWebSocketHandler implements SubProtocolCapable {

    private static final Logger log = LoggerFactory.getLogger(OcppWebSocketHandler.class);

    private final OcppRequestHandler requestHandler;
    private final EventPublisher publisher;
    private final DedupeStore dedupe;
    private final ConnectionRegistry connections;
    private final GatewayMetrics metrics;

    public OcppWebSocketHandler(OcppRequestHandler requestHandler, EventPublisher publisher,
                                DedupeStore dedupe, ConnectionRegistry connections, GatewayMetrics metrics) {
        this.requestHandler = requestHandler;
        this.publisher = publisher;
        this.dedupe = dedupe;
        this.connections = connections;
        this.metrics = metrics;
    }

    @Override
    public List<String> getSubProtocols() {
        return List.of(StationHandshakeInterceptor.SUBPROTOCOL);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String stationId = stationId(session);
        connections.register(stationId, session);
        log.info("Station {} connected", stationId);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String stationId = stationId(session);
        connections.unregister(stationId, session);
        log.info("Station {} disconnected ({})", stationId, status);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("Transport error for station {}: {}", stationId(session), exception.toString());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
        String stationId = stationId(session);
        OcppFrame frame;
        try {
            frame = OcppFrameCodec.parse(message.getPayload());
        } catch (OcppProtocolException e) {
            metrics.message(GatewayMetrics.UNPARSED_ACTION, "error");
            sendError(session, e);
            return;
        }

        switch (frame) {
            case OcppFrame.Call call -> handleCall(session, stationId, call);
            // Phase 1 sends no backend→station commands, so replies from the station are unexpected.
            case OcppFrame.CallResult result ->
                    log.debug("Station {} sent unexpected CALLRESULT {}", stationId, LogSafe.of(result.uniqueId()));
            case OcppFrame.CallError error ->
                    log.warn("Station {} sent CALLERROR {} {}", stationId, error.code(),
                            LogSafe.of(error.description()));
        }
    }

    private void handleCall(WebSocketSession session, String stationId, OcppFrame.Call call) throws IOException {
        String fingerprint = OcppRequestHandler.fingerprint(call);
        try {
            Optional<String> previousReply = dedupe.findReply(stationId, call.uniqueId(), fingerprint);
            if (previousReply.isPresent()) {
                log.debug("Duplicate {} {} from {}: replaying reply", LogSafe.of(call.action()),
                        LogSafe.of(call.uniqueId()), stationId);
                metrics.message(call.action(), "duplicate");
                send(session, previousReply.get());
                return;
            }

            OcppRequestHandler.Outcome outcome = requestHandler.handle(stationId, call);
            outcome.event().ifPresent(publisher::publish);
            String reply = OcppFrameCodec.serialize(new OcppFrame.CallResult(call.uniqueId(), outcome.responsePayload()));
            // Publish first, remember second: a crash in between leads to a re-publish of the same
            // eventId when the station retries, which consumers deduplicate (at-least-once).
            dedupe.saveReply(stationId, call.uniqueId(), fingerprint, reply);
            metrics.message(call.action(), "ok");
            send(session, reply);
        } catch (OcppProtocolException e) {
            metrics.message(call.action(), "error");
            sendError(session, e);
        } catch (RuntimeException e) {
            // Kafka or Redis trouble: tell the station to retry later; do not remember a reply.
            log.error("Failed to process {} {} from {}", LogSafe.of(call.action()), LogSafe.of(call.uniqueId()),
                    stationId, e);
            metrics.message(call.action(), "error");
            sendError(session, new OcppProtocolException(call.uniqueId(), OcppErrorCode.INTERNAL_ERROR,
                    "Temporary failure, please retry"));
        }
    }

    private void sendError(WebSocketSession session, OcppProtocolException e) throws IOException {
        metrics.error(e.code().wireName());
        log.debug("CALLERROR {} to {}: {}", e.code(), stationId(session), LogSafe.of(e.getMessage()));
        send(session, OcppFrameCodec.serialize(e.toFrame()));
    }

    private static void send(WebSocketSession session, String text) throws IOException {
        session.sendMessage(new TextMessage(text));
    }

    private static String stationId(WebSocketSession session) {
        return (String) session.getAttributes().get(StationHandshakeInterceptor.STATION_ID_ATTRIBUTE);
    }
}
