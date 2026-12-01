package dev.chargeflow.simulator;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The WebSocket upgrade request carries HTTP Basic credentials when a station password is configured. */
class OcppClientAuthTest {

    private HttpServer server;
    private final AtomicReference<String> authorization = new AtomicReference<>("unset");

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(401, -1); // refuse the upgrade; only the request header matters
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private String url() {
        return "ws://127.0.0.1:" + server.getAddress().getPort() + "/ocpp";
    }

    @Test
    void sendsBasicHeaderWithStationIdAsUsername() {
        var client = new OcppClient("CF-001", url(), Duration.ofSeconds(5), "s3cr3t:with-colon");

        assertThatThrownBy(client::connect).isInstanceOf(OcppCallException.class);

        assertThat(authorization.get()).isEqualTo("Basic " + Base64.getEncoder()
                .encodeToString("CF-001:s3cr3t:with-colon".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void sendsNoAuthorizationHeaderWithoutPassword() {
        var client = new OcppClient("CF-001", url(), Duration.ofSeconds(5), "");

        assertThatThrownBy(client::connect).isInstanceOf(OcppCallException.class);

        assertThat(authorization.get()).isNull();
    }
}
