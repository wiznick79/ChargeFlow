package dev.chargeflow.anomaly.explain;

import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.Severity;
import dev.chargeflow.anomaly.domain.SessionFact;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ExplanationDispatcherTest {

    private static final Instant T = Instant.parse("2026-03-01T10:00:00Z");
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final Finding finding = new Finding("R", Severity.MEDIUM, UUID.randomUUID(), Map.of());
    private final SessionFact fact = new SessionFact(UUID.randomUUID(), finding.sessionId(), "S", "C", T, T, T, 1);

    @Test
    void theExplanationIsStoredOffTheCallingThreadAndTruncatedTo500Characters() throws Exception {
        var caller = Thread.currentThread();
        var explainerThread = new AtomicReference<Thread>();
        var stored = new CopyOnWriteArrayList<String>();
        var done = new CountDownLatch(1);
        AnomalyExplainer explainer = (f, s) -> {
            explainerThread.set(Thread.currentThread());
            return Optional.of("x".repeat(900));
        };
        try (var dispatcher = ExplanationDispatcher.virtualThreads(explainer, (f, text) -> {
            stored.add(text);
            done.countDown();
        }, metrics)) {
            dispatcher.submit(finding, fact);
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(stored).hasSize(1);
        assertThat(stored.get(0)).hasSize(500);
        assertThat(explainerThread.get()).isNotSameAs(caller);
        assertThat(explainerThread.get().isVirtual()).isTrue();
    }

    @Test
    void anExplainerOrStoreThatThrowsNeverReachesTheCaller() {
        AnomalyExplainer boom = (f, s) -> {
            throw new IllegalStateException("boom");
        };
        try (var dispatcher = ExplanationDispatcher.virtualThreads(boom, (f, t) -> { }, metrics)) {
            dispatcher.submit(finding, fact);
        }   // close() waits for the task
        AnomalyExplainer fine = (f, s) -> Optional.of("ok");
        try (var dispatcher = ExplanationDispatcher.virtualThreads(fine, (f, t) -> {
            throw new IllegalStateException("db down");
        }, metrics)) {
            dispatcher.submit(finding, fact);
        }
        assertThat(metrics.counter("anomaly.explainer.failures").count()).isEqualTo(2);
    }

    @Test
    void anEmptyExplanationStoresNothing() {
        var stored = new CopyOnWriteArrayList<String>();
        try (var dispatcher = ExplanationDispatcher.virtualThreads((f, s) -> Optional.empty(),
                (f, t) -> stored.add(t), metrics)) {
            dispatcher.submit(finding, fact);
        }
        assertThat(stored).isEmpty();
    }

    @Test
    void theDisabledDispatcherIsInactiveAndDoesNothing() {
        try (var dispatcher = ExplanationDispatcher.disabled()) {
            dispatcher.submit(finding, fact);
            assertThat(dispatcher.isActive()).isFalse();
        }
    }
}
