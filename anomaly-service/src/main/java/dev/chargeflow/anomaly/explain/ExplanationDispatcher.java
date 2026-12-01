package dev.chargeflow.anomaly.explain;

import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.SessionFact;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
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
    private final ExecutorService executor;   // null when disabled

    private ExplanationDispatcher(AnomalyExplainer explainer, ExplanationStore store, Counter failures,
                                  ExecutorService executor) {
        this.explainer = explainer;
        this.store = store;
        this.failures = failures;
        this.executor = executor;
    }

    public static ExplanationDispatcher virtualThreads(AnomalyExplainer explainer, ExplanationStore store,
                                                       MeterRegistry metrics) {
        return new ExplanationDispatcher(explainer, store, metrics.counter("anomaly.explainer.failures"),
                Executors.newVirtualThreadPerTaskExecutor());
    }

    public static ExplanationDispatcher disabled() {
        return new ExplanationDispatcher(new NoopExplainer(), (f, t) -> { }, null, null);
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

    private void run(Finding finding, SessionFact fact) {
        try {
            Optional<String> text = explainer.explain(finding, fact);
            if (text.isPresent()) {
                String value = text.get();
                store.store(finding, value.length() > MAX_LENGTH ? value.substring(0, MAX_LENGTH) : value);
            }
        } catch (RuntimeException e) {
            failures.increment();
            log.warn("Explanation for {} finding failed: {}", finding.rule(), e.toString());
        }
    }

    /** Graceful shutdown: lets running calls finish (each is bounded by the request timeout). */
    @Override
    public void close() {
        if (executor != null) {
            executor.close();
        }
    }
}
