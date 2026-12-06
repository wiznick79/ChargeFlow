package dev.chargeflow.api;

import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Token auth on, against the real embedded Tomcat. NGINX does not treat {@code ..;} as a dot segment, so a
 * URI like {@code /api/..;/actuator/prometheus} matches the {@code /api} ingress route and reaches
 * api-dashboard unchanged; the token filter refuses to treat it as open but lets a valid read token
 * through. Tomcat normalises it to {@code /actuator/prometheus} for servlet mapping, yet Spring MVC
 * matches handlers on the raw request URI (path patterns: path parameters stripped per segment, no
 * {@code ..} resolution), so it ends as a 404 and the read token never reaches the actuator. This test pins
 * that: a change of the path-matching strategy that resolved {@code ..} would fail here. MockMvc cannot show
 * it (no Tomcat normalisation) and an HTTP client might normalise the path, so the requests are written
 * to a plain socket.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=false",
        "chargeflow.auth.enabled=true",
        "chargeflow.auth.open-paths=/actuator/**,/,/index.html,/app.js,/style.css"})
@AutoConfigureMetrics
@AutoConfigureTracing
@AutoConfigureMockMvc // only because the base class injects MockMvc; these tests use a socket
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ApiAuthRawPathIT extends AbstractApiAuthIT {

    @LocalServerPort
    int port;

    /** Sends one raw HTTP/1.1 GET and returns the whole response (status line, headers, body) as text. */
    private String rawGet(String rawUri, String authorization) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            String request = "GET " + rawUri + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + (authorization == null ? "" : "Authorization: " + authorization + "\r\n") + "\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            var buffer = new ByteArrayOutputStream();
            socket.getInputStream().transferTo(buffer);
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }

    private static int status(String response) {
        return Integer.parseInt(response.substring(9, 12));
    }

    @Test
    void theReadTokenCannotReachTheActuatorOrSwaggerThroughATraversal() throws Exception {
        for (String uri : new String[] {"/api/..;/actuator/prometheus", "/api/..;/actuator/metrics",
                "/api/..;/actuator", "/api/stations/..;/..;/actuator/prometheus", "/api/..;/v3/api-docs",
                "/api/%2e%2e/actuator/prometheus", "/api/..%3b/actuator/prometheus", "/api/../actuator/prometheus"}) {
            String withToken = rawGet(uri, "Bearer " + READ_TOKEN);
            assertThat(status(withToken)).as(uri + " with the read token").isEqualTo(404);
            assertThat(withToken).as(uri).doesNotContain("# HELP").doesNotContain("jvm_").doesNotContain("jvm.").doesNotContain(READ_TOKEN);
            // without a token the filter answers first: such a path is never open
            assertThat(status(rawGet(uri, null))).as(uri + " without a token").isEqualTo(401);
        }
    }

    @Test
    void ordinaryPathsAreUnchanged() throws Exception {
        assertThat(status(rawGet("/api/stations", "Bearer " + READ_TOKEN))).isEqualTo(200);
        assertThat(status(rawGet("/api/stations?size=10", "Bearer " + READ_TOKEN))).isEqualTo(200);
        assertThat(status(rawGet("/api/stations", null))).isEqualTo(401);
        assertThat(status(rawGet("/actuator/health/liveness", null))).isEqualTo(200);
        assertThat(status(rawGet("/app.js", null))).isEqualTo(200);
    }
}
