package dev.chargeflow.anomaly.explain;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.IdleZeroEnergy;
import dev.chargeflow.anomaly.domain.ImplausiblePower;
import dev.chargeflow.anomaly.domain.OverlappingCardUse;
import dev.chargeflow.anomaly.domain.SessionFact;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** The explainer against a JDK HttpServer on an ephemeral port; the real Anthropic API is never called. */
class ClaudeExplainerTest {

    private static final String API_KEY = "sk-ant-test-0123456789-secret";
    private static final Instant START = Instant.parse("2026-03-01T10:00:00Z");
    private static final String ID_TAG = "CARD-SECRET-77";
    private static final String STATION = "CF-STATION-42";
    private static final UUID SESSION = UUID.fromString("5b1c7c3e-9d0e-4f57-8a53-1f2d3c4b5a69");

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> keyHeaders = new CopyOnWriteArrayList<>();
    private final List<String> versionHeaders = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile String response = textResponse("Looks like a meter fault. Only a hint for a human.");
    private volatile long sleepMillis = 0;

    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private ListAppender<ILoggingEvent> logs;
    private Logger rootLogger;

    @BeforeEach
    void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        logs = new ListAppender<>();
        logs.start();
        rootLogger.addAppender(logs);
        rootLogger.setLevel(Level.ALL);
    }

    @AfterEach
    void stopStub() {
        server.stop(0);
        rootLogger.detachAppender(logs);
    }

    private void handle(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        paths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
        keyHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("x-api-key")));
        versionHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("anthropic-version")));
        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        try {
            Thread.sleep(sleepMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        byte[] out = response.getBytes(StandardCharsets.UTF_8);
        try {
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
        } catch (IOException clientGone) {
            // the client gave up (timeout test)
        } finally {
            exchange.close();
        }
    }

    private static String textResponse(String text) {
        return "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\""
                + text + "\"}],\"stop_reason\":\"end_turn\"}";
    }

    private ClaudeExplainer explainer(Duration timeout) {
        var properties = new ExplainerProperties(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                API_KEY, "claude-haiku-5-5", timeout, 4);
        return new ClaudeExplainer(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(), properties,
                metrics);
    }

    private double failures() {
        return metrics.counter("anomaly.explainer.failures").count();
    }

    private double requestCount() {
        return metrics.counter("anomaly.explainer.requests").count();
    }

    private static SessionFact fact(long energyWh, long windowSeconds) {
        return new SessionFact(UUID.randomUUID(), SESSION, STATION, ID_TAG, START, START.plusSeconds(windowSeconds),
                START.plusSeconds(windowSeconds), energyWh);
    }

    private static Finding implausible() {
        SessionFact fact = fact(100_000, 600);
        return new ImplausiblePower(350, 10).evaluate(fact, null).get(0);
    }

    // ---- success -------------------------------------------------------------------------------

    @Test
    void successReturnsTheTextAndSendsTheDocumentedRequest() {
        Optional<String> result = explainer(Duration.ofSeconds(5)).explain(implausible(), fact(100_000, 600));

        assertThat(result).contains("Looks like a meter fault. Only a hint for a human.");
        assertThat(paths).containsExactly("POST /v1/messages");
        assertThat(keyHeaders).containsExactly(API_KEY);
        assertThat(versionHeaders).containsExactly("2023-06-01");
        assertThat(bodies.get(0)).contains("\"model\":\"claude-haiku-5-5\"").contains("\"max_tokens\":200")
                .contains("\"role\":\"user\"");
        assertThat(requestCount()).isEqualTo(1);
        assertThat(failures()).isZero();
    }

    @Test
    void theFirstTextBlockIsUsedWhateverComesBeforeIt() {
        response = "{\"content\":[{\"type\":\"thinking\",\"thinking\":\"hm\"},{\"type\":\"text\",\"text\":\"second\"}]}";
        assertThat(explainer(Duration.ofSeconds(5)).explain(implausible(), fact(100_000, 600))).contains("second");
    }

    // ---- failures ------------------------------------------------------------------------------

    @Test
    void http500GivesNoExplanationAndCountsAFailure() {
        status = 500;
        response = "{\"type\":\"error\",\"error\":{\"message\":\"overloaded BODY-MARKER\"}}";

        assertThat(explainer(Duration.ofSeconds(5)).explain(implausible(), fact(100_000, 600))).isEmpty();

        assertThat(failures()).isEqualTo(1);
        assertThat(requestCount()).isEqualTo(1);
        // WARN level carries the status, never the response body
        assertThat(logs.list).anyMatch(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("500"));
        assertThat(logs.list).filteredOn(e -> e.getLevel().isGreaterOrEqual(Level.INFO))
                .noneMatch(e -> e.getFormattedMessage().contains("BODY-MARKER"));
    }

    @Test
    void aSlowServerTimesOutQuicklyAndCountsAFailure() {
        sleepMillis = 3_000;
        long t0 = System.nanoTime();

        assertThat(explainer(Duration.ofMillis(300)).explain(implausible(), fact(100_000, 600))).isEmpty();

        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(2));
        assertThat(failures()).isEqualTo(1);
    }

    @Test
    void malformedJsonGivesNoExplanationAndCountsAFailure() {
        response = "{this is not json";
        assertThat(explainer(Duration.ofSeconds(5)).explain(implausible(), fact(100_000, 600))).isEmpty();
        assertThat(failures()).isEqualTo(1);
    }

    @Test
    void aBodyWithoutATextBlockGivesNoExplanationAndCountsAFailure() {
        response = "{\"content\":[{\"type\":\"tool_use\",\"id\":\"x\"}]}";
        assertThat(explainer(Duration.ofSeconds(5)).explain(implausible(), fact(100_000, 600))).isEmpty();
        assertThat(failures()).isEqualTo(1);
    }

    @Test
    void anUnreachableServerGivesNoExplanationAndCountsAFailure() {
        ClaudeExplainer unreachable = explainer(Duration.ofSeconds(2));
        server.stop(0);
        assertThat(unreachable.explain(implausible(), fact(100_000, 600))).isEmpty();
        assertThat(failures()).isEqualTo(1);
    }

    // ---- privacy -------------------------------------------------------------------------------

    @Test
    void theRequestBodyHasTheRuleAndTheNumbersButNoIdentifiers() {
        var explainer = explainer(Duration.ofSeconds(5));
        SessionFact power = fact(100_000, 600);
        explainer.explain(new ImplausiblePower(350, 10).evaluate(power, null).get(0), power);

        SessionFact idle = fact(0, 7200);
        explainer.explain(new IdleZeroEnergy(Duration.ofMinutes(30)).evaluate(idle, null).get(0), idle);

        Finding overlap = new Finding(OverlappingCardUse.NAME, dev.chargeflow.anomaly.domain.Severity.HIGH, SESSION,
                new java.util.LinkedHashMap<>(java.util.Map.of("idTag", ID_TAG, "stationId", STATION,
                        "otherSessionCount", 2, "otherSessions", List.of(java.util.Map.of("sessionId",
                                "0f0f0f0f-0000-4000-8000-000000000001", "stationId", "CF-OTHER-9")))));
        explainer.explain(overlap, fact(3_700, 1800));

        assertThat(bodies).hasSize(3);
        for (String body : bodies) {
            assertThat(body).doesNotContain(ID_TAG).doesNotContain(STATION).doesNotContain(SESSION.toString())
                    .doesNotContain("CF-OTHER-9").doesNotContain("0f0f0f0f-0000-4000-8000-000000000001");
        }
        assertThat(bodies.get(0)).contains("IMPLAUSIBLE_POWER").contains("HIGH").contains("100").contains("600")
                .contains("10 minutes").contains("350");
        assertThat(bodies.get(1)).contains("IDLE_ZERO_ENERGY").contains("MEDIUM").contains("120 minutes")
                .contains("30 minutes");
        assertThat(bodies.get(2)).contains("OVERLAPPING_CARD_USE").contains("2 other");
        assertThat(bodies.get(0)).containsIgnoringCase("2 sentences").containsIgnoringCase("hint")
                .containsIgnoringCase("fraud");
    }

    @Test
    void theApiKeyIsSentButNeverLogged() {
        var explainer = explainer(Duration.ofMillis(300));
        explainer.explain(implausible(), fact(100_000, 600));            // success
        status = 500;
        explainer.explain(implausible(), fact(100_000, 600));            // http error
        response = "{broken";
        status = 200;
        explainer.explain(implausible(), fact(100_000, 600));            // malformed
        sleepMillis = 2_000;
        explainer.explain(implausible(), fact(100_000, 600));            // timeout

        assertThat(keyHeaders).isNotEmpty().allMatch(API_KEY::equals);
        assertThat(logs.list).isNotEmpty();
        assertThat(logs.list).noneMatch(e -> e.getFormattedMessage().contains(API_KEY)
                || String.valueOf(e.getThrowableProxy()).contains(API_KEY)
                || e.getArgumentArray() != null && java.util.Arrays.toString(e.getArgumentArray()).contains(API_KEY));
        assertThat(new ExplainerProperties(true, "http://x", API_KEY, "m", Duration.ofSeconds(1), 4).toString())
                .doesNotContain(API_KEY);
    }
}
