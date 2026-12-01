# ADR 0014: Optional LLM explanations of anomalies

- Status: Accepted
- Date: 2026-12-01

## Context

The rules of ADR 0013 produce rows like `IMPLAUSIBLE_POWER / HIGH` with a JSON `detail`. An operator
reading the list has to translate that into "what happened and what should I look at". A language
model can write that sentence. It can also be wrong, cost money, be unavailable, and, if used
carelessly, send data about customers to a third party. The `anomaly.explanation` column has been
reserved for this since the first migration.

## Decision

1. **Off by default.** `chargeflow.anomaly.explainer.enabled` is `false`. Then the bean is a
   `NoopExplainer`, no `HttpClient` is created, no executor and no thread exist, and nothing leaves the
   system. Enabling it is an operator's decision (see Data protection below). With it on, a missing
   `ANTHROPIC_API_KEY` (`chargeflow.anomaly.explainer.api-key`) fails startup with a message saying so.
2. **Advisory text, never an input.** The reply is stored verbatim (cut at 500 characters) in
   `anomaly.explanation` and shown to a human. No rule, threshold, severity or consumer decision reads
   it, it is not parsed, and it is not fed back into the history the rules evaluate.
3. **Failure isolation.** The call happens after the transaction that wrote the anomaly has committed,
   on a virtual thread of a private executor (the Kafka listener threads are platform threads, ADR 0009,
   and are never used for the call). The consumer only hands the finding over and moves on. A status
   other than 200, a timeout, an unreachable host, malformed JSON or an answer without a `text` block
   gives "no explanation": a WARN line without the response body (a truncated body is logged at DEBUG
   only), and `anomaly_explainer_failures_total` goes up. `anomaly_explainer_requests_total` counts the
   calls. Whatever happens, the `anomaly` row exists, the offset is committed and the rules were not
   affected. A lost explanation is not retried: it is a hint, and a retry loop is the first step towards
   coupling the consumer to a third party.
4. **Cost control.** One call per newly inserted anomaly. A redelivered event and a replay that meets
   `ON CONFLICT (session_id, rule)` insert nothing and therefore call nothing; the write is
   `UPDATE ... SET explanation = ? WHERE id = ? AND explanation IS NULL`, so even a second call could not
   overwrite the first text. `max_tokens` is 200, the default model is a haiku-class one
   (`claude-haiku-5-5`, `chargeflow.anomaly.explainer.model`), the request timeout is 10 s
   (`.timeout`). Concurrency is capped: at most `chargeflow.anomaly.explainer.max-concurrent` (default 4, at
   least 1) calls are in flight. Each submission waits for a permit up to the configured timeout; if it
   gets none in time, or the service is shutting down, that explanation is dropped and counted in
   `anomaly_explainer_dropped_total`. A dropped (or failed) explanation is never retried, so a burst of
   anomalies can leave some rows without a hint; the counters show how many. The cap also bounds how
   long shutdown waits. There is no per-hour cap.
5. **No SDK.** One POST to `{base-url}/v1/messages` with `x-api-key`, `anthropic-version: 2023-06-01`
   and a JSON body built with Jackson, over the JDK `HttpClient`. That is about 100 lines, adds no
   dependency to the image or the supply chain, has no transitive HTTP stack to align with the rest of
   the service, and is testable against a JDK `HttpServer` on an ephemeral port (`base-url` is
   configurable for that). The price is that we follow API changes by hand; the surface we use is one
   endpoint.

## Privacy: what leaves the system and what does not

Sent: the rule name, the severity, and numbers derived from the session: energy in kWh, session
duration, charging window and average power in kW, the configured limit or threshold, and the count of
overlapping sessions. The prompt is a fixed template (`ExplanationPrompt`) that says "a card" and
"another station".

Not sent: the `idTag` (card), the session id, the station id, connector, any timestamp or date, any
customer, tariff or billing data, and the identifiers listed inside the `OVERLAPPING_CARD_USE` detail.
`ClaudeExplainerTest` asserts on the raw request body that neither the card, the session id nor the
station id is in it, and that the API key is in the header but in no log line. The API key is bound from
the environment, kept out of `toString()` of the properties, and never logged.

This is anonymised by omission, not proof against re-identification: the combination of an unusual
energy figure and a duration could in theory point at one session to someone who also holds the
operator's data. It is a small risk, but it is not zero.

## Data protection

Enabling the explainer sends operational data about charging sessions to a third party (Anthropic).
Whether that is allowed depends on the operator's contracts, jurisdiction and data processing
agreements, and on whether the numbers above count as personal data in their context. That is the
operator's decision, which is why the switch is off in the code, in `application.yml` and in the Helm
chart (`CHARGEFLOW_ANOMALY_EXPLAINER_ENABLED: "false"`), and why the chart takes the key from an optional
Secret `anthropic` (key `api-key`) that the chart does not create. Review the provider's current terms on
retention and training before enabling it with real traffic.

## Consequences

- An anomaly can briefly exist without an explanation, and can keep `explanation = NULL` forever when the
  call failed. Readers must treat the column as optional.
- Explanations are generated once and not regenerated when the thresholds change.
- A pod stopping waits only for the calls already running (each bounded by the 10 s timeout); queued ones
  are dropped.
- Model output is untrusted text: it is rendered as text by whoever shows it, never as markup.
