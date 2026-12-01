package dev.chargeflow.anomaly.domain;

import java.util.Map;
import java.util.UUID;

/**
 * One rule's verdict on one session. {@code detail} is stored as JSON; keep it to values Jackson
 * writes as they are (strings, numbers, lists and maps of them).
 */
public record Finding(String rule, Severity severity, UUID sessionId, Map<String, Object> detail) {
}
