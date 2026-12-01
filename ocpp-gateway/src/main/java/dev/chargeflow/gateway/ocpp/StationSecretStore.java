package dev.chargeflow.gateway.ocpp;

import java.util.Optional;

/** SHA-256 hex of each station's secret (OCPP security profile 1). Backed by a Redis hash, see ADR 0010. */
public interface StationSecretStore {

    Optional<String> sha256(String stationId);
}
