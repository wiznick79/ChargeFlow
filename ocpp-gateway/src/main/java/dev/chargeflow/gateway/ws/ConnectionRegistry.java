package dev.chargeflow.gateway.ws;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The live connection of each station. A reconnect replaces (and closes) the previous session. */
public class ConnectionRegistry {

    /** Custom close code: a newer connection from the same station took over. */
    public static final CloseStatus REPLACED = new CloseStatus(4000, "Replaced by a newer connection");

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();

    public void register(String stationId, WebSocketSession session) {
        WebSocketSession previous = sessions.put(stationId, session);
        if (previous != null && previous != session && previous.isOpen()) {
            try {
                previous.close(REPLACED);
            } catch (IOException ignored) {
                // the old connection is already broken; nothing else to do
            }
        }
    }

    /** Removes the session only if it is still the current one (a replaced session must not evict its successor). */
    public void unregister(String stationId, WebSocketSession session) {
        sessions.remove(stationId, session);
    }

    public int size() {
        return sessions.size();
    }
}
