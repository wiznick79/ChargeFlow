package dev.chargeflow.anomaly.explain;

import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.SessionFact;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs the explainer for a new anomaly on a virtual thread, after the transaction that wrote it has
 * committed, and stores the answer. Nothing here can reach the caller: {@link #submit} only hands the work
 * over, and every failure inside is caught, counted and logged. The disabled dispatcher owns no executor,
 * so with the explainer off no thread exists. The executor is private on purpose (not an {@code Executor}
 * bean, which would switch off Spring Boot's own task executor).
 */
public class ExplanationDispatcher implements AutoCloseable {

    /** Longest explanation that is stored; anything beyond is cut. */
    static final int MAX_LENGTH = 500;

    private static final Logger log = LoggerFactory.getLogger(ExplanationDispatcher.class);

    private final AnomalyExplainer explainer;
    private final ExplanationStore store;
    private final Counter failures;
    private final Counter dropped;
    private final ExecutorService executor;   // null when disabled
    private final Semaphore permits;
    private final Duration acquireTimeout;
    private volatile boolean closing;

    private ExplanationDispatcher(AnomalyExplainer explainer, ExplanationStore store, Counter failures,
                                  Counter dropped, ExecutorService executor, int maxConcurrent,
                                  Duration acquireTimeout) {
        this.explainer = explainer;
        this.store = store;
        this.failures = failures;
        this.dropped = dropped;
        this.executor = executor;
        this.permits = new Semaphore(Math.max(1, maxConcurrent));
        this.acquireTimeout = acquireTimeout;
    }

    /**
     * At most {@code maxConcurrent} calls run at once; a task that cannot get a permit within
     * {@code acquireTimeout}, or finds the dispatcher closing, is dropped and counted in
     * {@code anomaly.explainer.dropped}.
     */
    public static ExplanationDispatcher virtualThreads(AnomalyExplainer explainer, ExplanationStore store,
                                                       MeterRegistry metrics, int maxConcurrent,
                                                       Duration acquireTimeout) {
        return new ExplanationDispatcher(explainer, store, metrics.counter("anomaly.explainer.failures"),
                metrics.counter("anomaly.explainer.dropped"), Executors.newVirtualThreadPerTaskExecutor(),
                maxConcurrent, acquireTimeout);
    }

    public static ExplanationDispatcher virtualThreads(AnomalyExplainer explainer, ExplanationStore store,
                                                       MeterRegistry metrics) {
        return virtualThreads(explainer, store, metrics, 4, Duration.ofSeconds(10));
    }

    public static ExplanationDispatcher disabled() {
        return new ExplanationDispatcher(new NoopExplainer(), (f, t) -> { }, null, null, null, 1, Duration.ZERO);
    }

    public boolean isActive() {
        return executor != null;
    }

    /** Fire and forget; never throws. */
    public void submit(Finding finding, SessionFact fact) {
        if (executor == null) {
            return;
        }
        try {
            executor.execute(() -> run(finding, fact));
        } catch (RuntimeException e) {   // shutting down
            log.warn("Explanation for {} finding not started: {}", finding.rule(), e.toString());
        }
    }

    private boolean acquire() throws InterruptedException {
        long deadline = System.nanoTime() + acquireTimeout.toNanos();
        while (!closing) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return false;
            }
            if (permits.tryAcquire(Math.min(left, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)) {
                return true;
            }
        }
        return false;
    }

    private void run(Finding finding, SessionFact fact) {
        boolean acquired;
        try {
            acquired = acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            dropped.increment();
            log.warn("Explanation for {} finding dropped: explainer busy or shutting down", finding.rule());
            return;
        }
        try {
            Optional<String> text = explainer.explain(finding, fact);
            if (text.isPresent()) {
                String value = text.get();
                store.store(finding, truncate(value));
            }
        } catch (RuntimeException e) {
            failures.increment();
            log.warn("Explanation for {} finding failed: {}", finding.rule(), e.toString());
        } finally {
            permits.release();
        }
    }

    /** Cuts at 500 chars without splitting a surrogate pair. */
    static String truncate(String value) {
        if (value.length() <= MAX_LENGTH) {
            return value;
        }
        int end = Character.isHighSurrogate(value.charAt(MAX_LENGTH - 1)) ? MAX_LENGTH - 1 : MAX_LENGTH;
        return value.substring(0, end);
    }

    /** Graceful shutdown: lets running calls finish (each is bounded by the request timeout). */
    @Override
    public void close() {
        closing = true;   // queued tasks drop within ~100 ms; running calls finish
        if (executor != null) {
            executor.close();
        }
    }
}
