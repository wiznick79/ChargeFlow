package dev.chargeflow.anomaly.explain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.chargeflow.anomaly.domain.Finding;
import dev.chargeflow.anomaly.domain.SessionFact;
import dev.chargeflow.common.json.ChargeFlowJson;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;

/**
 * Asks the Anthropic Messages API for a two-sentence hint (ADR 0014). Plain {@link HttpClient}, no SDK.
 * Every failure (status other than 200, timeout, unreachable, malformed JSON, no text block) is logged
 * at WARN without the response body, counted in {@code anomaly_explainer_failures_total} and returned as
 * "no explanation". The API key is only ever put into the request header.
 */
public class ClaudeExplainer implements AnomalyExplainer {

    private static final Logger log = LoggerFactory.getLogger(ClaudeExplainer.class);
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final int MAX_TOKENS = 200;

    private final HttpClient client;
    private final ExplainerProperties properties;
    private final URI endpoint;
    private final Counter requests;
    private final Counter failures;
    private final ObjectMapper mapper = ChargeFlowJson.mapper();

    public ClaudeExplainer(HttpClient client, ExplainerProperties properties, MeterRegistry metrics) {
        this.client = client;
        this.properties = properties;
        String base = properties.baseUrl().endsWith("/")
                ? properties.baseUrl().substring(0, properties.baseUrl().length() - 1) : properties.baseUrl();
        this.endpoint = URI.create(base + "/v1/messages");
        this.requests = metrics.counter("anomaly.explainer.requests");
        this.failures = metrics.counter("anomaly.explainer.failures");
    }

    @Override
    public Optional<String> explain(Finding finding, SessionFact fact) {
        requests.increment();
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", properties.model());
            body.put("max_tokens", MAX_TOKENS);
            body.putArray("messages").addObject().put("role", "user").put("content",
                    ExplanationPrompt.build(finding, fact));
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(properties.timeout())
                    .header("x-api-key", properties.apiKey())
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.debug("Explainer HTTP {} body (truncated): {}", response.statusCode(), truncate(response.body()));
                return fail("HTTP " + response.statusCode(), finding);
            }
            Optional<String> text = firstText(mapper.readTree(response.body()));
            if (text.isEmpty()) {
                log.debug("Explainer answer without a text block (truncated): {}", truncate(response.body()));
                return fail("no text block in the answer", finding);
            }
            return text;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("interrupted", finding);
        } catch (IOException | RuntimeException e) {   // timeout, connection failure, malformed JSON
            return fail(e.getClass().getSimpleName(), finding);
        }
    }

    private static Optional<String> firstText(JsonNode root) {
        JsonNode content = root.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                if ("text".equals(block.path("type").asText()) && block.path("text").isTextual()
                        && !block.path("text").asText().isBlank()) {
                    return Optional.of(block.path("text").asText().strip());
                }
            }
        }
        return Optional.empty();
    }

    private Optional<String> fail(String reason, Finding finding) {
        failures.increment();
        log.warn("No explanation for {} finding: {}", finding.rule(), reason);
        return Optional.empty();
    }

    private static String truncate(String s) {
        return s == null ? "" : s.length() <= 300 ? s : s.substring(0, 300) + "...";
    }
}
