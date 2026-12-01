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
            awaitFailures(1);
        }
        AnomalyExplainer fine = (f, s) -> Optional.of("ok");
        try (var dispatcher = ExplanationDispatcher.virtualThreads(fine, (f, t) -> {
            throw new IllegalStateException("db down");
        }, metrics)) {
            dispatcher.submit(finding, fact);
            awaitFailures(2);
        }
        assertThat(metrics.counter("anomaly.explainer.failures").count()).isEqualTo(2);
    }

    private void awaitFailures(int n) {
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> metrics.counter("anomaly.explainer.failures").count() >= n);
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
    void truncationDoesNotSplitASurrogatePair() {
        String emoji = "😀";                          // 2 chars
        String s = "a".repeat(499) + emoji + "tail";           // high surrogate at index 499
        assertThat(ExplanationDispatcher.truncate(s)).hasSize(499).isEqualTo("a".repeat(499));
        String t = "a".repeat(498) + emoji + "tail";           // the pair ends exactly at 500
        assertThat(ExplanationDispatcher.truncate(t)).hasSize(500).endsWith(emoji);
    }

    @Test
    void neverMoreThanMaxConcurrentCallsAreInFlightAndTheRestWaitOrAreDropped() {
        var inFlight = new java.util.concurrent.atomic.AtomicInteger();
        var peak = new java.util.concurrent.atomic.AtomicInteger();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        AnomalyExplainer slow = (f, s) -> {
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            calls.incrementAndGet();
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            return Optional.of("x");
        };
        var stored = new CopyOnWriteArrayList<String>();
        // 10 submissions, 2 at a time, 300 ms each, 700 ms patience: some get through, the rest are dropped
        try (var dispatcher = ExplanationDispatcher.virtualThreads(slow, (f, t) -> stored.add(t), metrics, 2,
                java.time.Duration.ofMillis(700))) {
            for (int i = 0; i < 10; i++) {
                dispatcher.submit(finding, fact);
            }
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(
                    () -> stored.size() + (int) metrics.counter("anomaly.explainer.dropped").count() == 10);
        }
        assertThat(peak.get()).isEqualTo(2);
        double dropped = metrics.counter("anomaly.explainer.dropped").count();
        assertThat(calls.get() + (int) dropped).isEqualTo(10);
        assertThat(calls.get()).isBetween(2, 6);
        assertThat(dropped).isGreaterThan(0);
        assertThat(stored).hasSize(calls.get());
    }

    @Test
    void queuedWorkIsDroppedOnShutdownInsteadOfHangingIt() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        AnomalyExplainer blocking = (f, s) -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Optional.empty();
        };
        var dispatcher = ExplanationDispatcher.virtualThreads(blocking, (f, t) -> { }, metrics, 1,
                java.time.Duration.ofSeconds(60));
        for (int i = 0; i < 5; i++) {
            dispatcher.submit(finding, fact);
        }
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        var closer = Thread.ofPlatform().start(dispatcher::close);
        Thread.sleep(500);        // the four queued tasks have seen "closing" and dropped; one is still running
        assertThat(metrics.counter("anomaly.explainer.dropped").count()).isEqualTo(4);
        release.countDown();
        closer.join(5_000);
        assertThat(closer.isAlive()).isFalse();
    }

    @Test
    void theDisabledDispatcherIsInactiveAndDoesNothing() {
        try (var dispatcher = ExplanationDispatcher.disabled()) {
            dispatcher.submit(finding, fact);
            assertThat(dispatcher.isActive()).isFalse();
        }
    }
}
