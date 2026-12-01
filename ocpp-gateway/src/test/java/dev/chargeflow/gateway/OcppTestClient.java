package dev.chargeflow.gateway;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** A tiny OCPP station for tests: sends raw text frames and queues what the gateway answers. */
final class OcppTestClient implements AutoCloseable {

    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    private final WebSocket socket;

    private OcppTestClient(WebSocket socket) {
        this.socket = socket;
    }

    static OcppTestClient connect(int port, String stationId) {
        return connect(port, stationId, null);
    }

    /** Connects with HTTP Basic credentials (user = station id) when {@code password} is not null. */
    static OcppTestClient connect(int port, String stationId, String password) {
        var listener = new Listener();
        var builder = HttpClient.newHttpClient().newWebSocketBuilder();
        if (password != null) {
            builder.header("Authorization", "Basic " + java.util.Base64.getEncoder()
                    .encodeToString((stationId + ":" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        WebSocket socket = builder
                .subprotocols("ocpp1.6")
                .connectTimeout(Duration.ofSeconds(5))
                .buildAsync(URI.create("ws://localhost:" + port + "/ocpp/" + stationId), listener)
                .join();
        var client = new OcppTestClient(socket);
        listener.target = client.received;
        return client;
    }

    void send(String frame) {
        socket.sendText(frame, true).join();
    }

    /** Next frame from the gateway; fails the test if none arrives in 5 seconds. */
    String next() throws InterruptedException {
        String frame = received.poll(5, TimeUnit.SECONDS);
        if (frame == null) {
            throw new AssertionError("No frame received from gateway within 5s");
        }
        return frame;
    }

    boolean isOpen() {
        return !socket.isInputClosed() && !socket.isOutputClosed();
    }

    @Override
    public void close() {
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
    }

    private static final class Listener implements WebSocket.Listener {
        volatile BlockingQueue<String> target;
        private final StringBuilder partial = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                // the queue is assigned right after connect(); frames only arrive after we send something
                target.add(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }
    }
}
