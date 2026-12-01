package dev.chargeflow.common;

/**
 * Redis key layout shared by services.
 *
 * <ul>
 *   <li>{@link #CARDS}: set of accepted RFID tags (read by the gateway, loaded by session-service)</li>
 *   <li>{@link #TRANSACTION_ID}: counter for network-wide unique transaction ids (gateway)</li>
 *   <li>{@link #STATIONS}: set of all station ids seen</li>
 *   <li>{@link #STATION_SECRETS}: hash stationId to SHA-256 hex of the station's secret (read by the
 *       gateway, written by session-service)</li>
 *   <li>{@link #station(String)}: hash with the live state of one station</li>
 *   <li>{@link #stationOnline(String)}: flag with a TTL; present means "heard from recently"</li>
 * </ul>
 */
public final class RedisKeys {

    public static final String CARDS = "chargeflow:cards";
    public static final String TRANSACTION_ID = "chargeflow:transaction-id";
    public static final String STATIONS = "chargeflow:stations";
    public static final String STATION_SECRETS = "chargeflow:station-secrets";

    public static String station(String stationId) {
        return "chargeflow:station:" + stationId;
    }

    public static String stationOnline(String stationId) {
        return "chargeflow:station:" + stationId + ":online";
    }

    private RedisKeys() {
    }
}
