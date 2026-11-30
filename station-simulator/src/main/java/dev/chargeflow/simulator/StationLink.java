package dev.chargeflow.simulator;

import com.fasterxml.jackson.databind.JsonNode;

/** The station's connection to the gateway; abstracted so the scenario logic can be tested. */
public interface StationLink extends AutoCloseable {

    boolean isConnected();

    /** @throws OcppCallException if the connection cannot be established */
    void connect();

    /**
     * Sends a CALL and waits for its CALLRESULT.
     *
     * @param duplicate send the identical frame twice (same unique id) to simulate a re-send
     * @return the CALLRESULT payload
     * @throws OcppCallException on CALLERROR, timeout or a broken connection
     */
    JsonNode call(String action, Object payload, boolean duplicate);

    /** Drops the connection without a closing handshake (simulates a network failure). */
    void abort();

    @Override
    void close();
}
