package dev.chargeflow.api.model;

public record ConnectorView(int id, String status, String sessionId, Integer powerW) {
}
