package dev.chargeflow.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import dev.chargeflow.common.ocpp.OcppFrame;
import dev.chargeflow.common.ocpp.OcppFrameCodec;
import dev.chargeflow.common.ocpp.OcppPayloads;
import dev.chargeflow.common.ocpp.OcppProtocolException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/** OCPP-J client over the JDK WebSocket: correlates CALLRESULT/CALLERROR frames with their CALL. */
public final class OcppClient implements StationLink {

    private static final Logger log = LoggerFactory.getLogger(OcppClient.class);

    private final String stationId;
    private final URI uri;
    private final Duration timeout;
    private final String authorization; // HTTP Basic header value, or null when no password is configured
    private final HttpClient http = HttpClient.newHttpClient();
    private final Map<String, CompletableFuture<OcppFrame>> pending = new ConcurrentHashMap<>();
    private final AtomicLong idCounter = new AtomicLong();
    private final ReentrantLock sendLock = new ReentrantLock();
    private volatile WebSocket socket;
    private volatile boolean connected;

    /** The Authorization header value sent on the handshake, or null when no password is configured. */
    String authorizationHeader() {
        return authorization;
    }

    /** @param password the station's secret; blank means no Authorization header (no station auth) */
    public OcppClient(String stationId, String gatewayUrl, Duration timeout, String password) {
        this.stationId = stationId;
        this.uri = URI.create(gatewayUrl.endsWith("/") ? gatewayUrl + stationId : gatewayUrl + "/" + stationId);
        this.timeout = timeout;
        this.authorization = password == null || password.isBlank() ? null : "Basic " + Base64.getEncoder()
                .encodeToString((stationId + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public void connect() {
        try {
            var builder = http.newWebSocketBuilder().subprotocols("ocpp1.6").connectTimeout(timeout);
            if (authorization != null) {
                builder.header("Authorization", authorization);
            }
            socket = builder.buildAsync(uri, new Listener())
                    .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            connected = true;
            log.info("{} connected to {}", stationId, uri);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OcppCallException("Interrupted while connecting", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new OcppCallException("Cannot connect to " + uri + ": " + e.getMessage(), e);
        }
    }

    @Override
    public JsonNode call(String action, Object payload, boolean duplicate) {
        if (!connected) {
            throw new OcppCallException("Not connected");
        }
        String uniqueId = stationId + "-" + idCounter.incrementAndGet();
        String frame = OcppFrameCodec.serialize(new OcppFrame.Call(uniqueId, action, OcppPayloads.toJson(payload)));
        var reply = new CompletableFuture<OcppFrame>();
        pending.put(uniqueId, reply);
        try {
            sendText(frame);
            if (duplicate) {
                log.debug("{} re-sending {} {}", stationId, action, uniqueId);
                sendText(frame); // the second reply finds no pending call and is ignored
            }
            OcppFrame response = reply.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return switch (response) {
                case OcppFrame.CallResult result -> result.payload();
                case OcppFrame.CallError error ->
                        throw new OcppCallException(action + " rejected: " + error.code() + " " + error.description());
                case OcppFrame.Call call -> throw new OcppCallException("Unexpected CALL as reply");
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OcppCallException("Interrupted during " + action, e);
        } catch (ExecutionException | TimeoutException e) {
            throw new OcppCallException(action + " failed: " + e.getMessage(), e);
        } finally {
            pending.remove(uniqueId);
        }
    }

    private void sendText(String frame) throws ExecutionException, InterruptedException, TimeoutException {
        // A ReentrantLock instead of synchronized so virtual threads do not pin their carrier while
        // waiting; the JDK WebSocket forbids overlapping sends.
        sendLock.lock();
        try {
            log.debug("{} -> {}", stationId, frame);
            socket.sendText(frame, true).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public void abort() {
        WebSocket current = socket;
        if (current != null) {
            current.abort();
        }
        markDisconnected(new OcppCallException("Connection aborted"));
    }

    @Override
    public void close() {
        WebSocket current = socket;
        if (current != null && connected) {
            current.sendClose(WebSocket.NORMAL_CLOSURE, "simulator stopping");
        }
        markDisconnected(new OcppCallException("Closed"));
    }

    private void markDisconnected(Throwable reason) {
        connected = false;
        pending.values().forEach(f -> f.completeExceptionally(reason));
    }

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder partial = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                handle(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            log.info("{} connection closed by gateway: {} {}", stationId, statusCode, reason);
            markDisconnected(new OcppCallException("Connection closed: " + statusCode));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.warn("{} connection error: {}", stationId, error.toString());
            markDisconnected(error);
        }

        private void handle(String text) {
            log.debug("{} <- {}", stationId, text);
            try {
                OcppFrame frame = OcppFrameCodec.parse(text);
                CompletableFuture<OcppFrame> waiting = pending.get(frame.uniqueId());
                if (waiting != null) {
                    waiting.complete(frame);
                } else {
                    log.debug("{} ignoring reply without pending call: {}", stationId, frame.uniqueId());
                }
            } catch (OcppProtocolException e) {
                log.warn("{} received malformed frame: {}", stationId, e.getMessage());
            }
        }
    }
}
