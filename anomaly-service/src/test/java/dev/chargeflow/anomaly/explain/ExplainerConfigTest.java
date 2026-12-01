package dev.chargeflow.anomaly.explain;

import com.sun.net.httpserver.HttpServer;
import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.Severity;
import dev.chargeflow.anomaly.domain.SessionFact;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ExplainerConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ExplainerConfig.class)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(ExplanationStore.class, () -> (f, t) -> { });

    @Test
    void disabledByDefaultIsANoopWithZeroHttpCallsAndZeroThreads() throws Exception {
        var hits = new AtomicInteger();
        HttpServer stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        stub.start();
        try {
            runner.withPropertyValues("chargeflow.anomaly.explainer.base-url=http://127.0.0.1:"
                    + stub.getAddress().getPort()).run(context -> {
                assertThat(context.getBean(AnomalyExplainer.class)).isInstanceOf(NoopExplainer.class);
                var dispatcher = context.getBean(ExplanationDispatcher.class);
                Instant t = Instant.now();
                var finding = new Finding("R", Severity.HIGH, UUID.randomUUID(), Map.of());
                dispatcher.submit(finding, new SessionFact(UUID.randomUUID(), finding.sessionId(), "S", "C", t, t, t, 1));
                assertThat(dispatcher.isActive()).isFalse();
                assertThat(context.getBean(AnomalyExplainer.class).explain(finding, null)).isEmpty();
            });
            Thread.sleep(200);
            assertThat(hits).hasValue(0);
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void enabledWithAKeyUsesTheClaudeExplainerWithTheDocumentedDefaults() {
        runner.withPropertyValues("chargeflow.anomaly.explainer.enabled=true",
                "chargeflow.anomaly.explainer.api-key=k").run(context -> {
            assertThat(context.getBean(AnomalyExplainer.class)).isInstanceOf(ClaudeExplainer.class);
            assertThat(context.getBean(ExplanationDispatcher.class).isActive()).isTrue();
            var props = context.getBean(ExplainerProperties.class);
            assertThat(props.model()).isEqualTo("claude-haiku-5-5");
            assertThat(props.baseUrl()).isEqualTo("https://api.anthropic.com");
            assertThat(props.timeout()).hasSeconds(10);
        });
    }

    @Test
    void enabledWithoutAKeyFailsStartupWithAClearMessage() {
        runner.withPropertyValues("chargeflow.anomaly.explainer.enabled=true", "chargeflow.anomaly.explainer.api-key=")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(allMessages(context.getStartupFailure())).contains("ANTHROPIC_API_KEY");
                });
    }

    private static String allMessages(Throwable t) {
        var sb = new StringBuilder();
        for (; t != null; t = t.getCause()) {
            sb.append(t.getMessage()).append('\n');
        }
        return sb.toString();
    }
}
