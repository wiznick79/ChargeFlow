package dev.chargeflow.common;

/**
 * Kafka topic names and consumer groups shared by all services.
 */
public final class Topics {

    /** Key: stationId. Value: {@link dev.chargeflow.common.event.StationEvent}. 6 partitions. */
    public static final String STATION_EVENTS = "ocpp.station-events";
    /** Key: sessionId. Value: {@link dev.chargeflow.common.event.SessionCompleted}. */
    public static final String SESSION_COMPLETED = "session.completed";
    /** Key: sessionId. Value: {@link dev.chargeflow.common.event.ChargeDetailRecord}. */
    public static final String CDR_CREATED = "billing.cdr-created";

    /** Dead-letter topic naming convention: original topic + suffix. */
    public static final String DLT_SUFFIX = ".dlt";

    public static final int STATION_EVENTS_PARTITIONS = 6;

    public static final String GROUP_SESSION_SERVICE = "session-service";
    /** session-service's consumer of {@link #CDR_CREATED} (monthly card spend, ADR 0011). */
    public static final String GROUP_SESSION_SERVICE_SPEND = "session-service-spend";
    public static final String GROUP_BILLING_SERVICE = "billing-service";
    /** anomaly-service's consumer of {@link #SESSION_COMPLETED} (transaction anomaly rules, ADR 0013). */
    public static final String GROUP_ANOMALY_SERVICE = "anomaly-service";

    public static String dlt(String topic) {
        return topic + DLT_SUFFIX;
    }

    private Topics() {
    }
}
