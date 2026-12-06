package dev.chargeflow.gateway.ws;

/**
 * Makes text a station controls (URL path, OCPP unique id, action, CALLERROR description) safe to log:
 * control characters (CR and LF in particular, which could forge log lines) become {@code ?}, and the
 * text is cut at {@value #MAX_LENGTH} characters so one message cannot flood the log.
 */
final class LogSafe {

    static final int MAX_LENGTH = 128;

    static String of(String value) {
        if (value == null) {
            return "null";
        }
        int length = Math.min(value.length(), MAX_LENGTH);
        var out = new StringBuilder(length + 3);
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            out.append(Character.isISOControl(c) || c == ' ' || c == ' ' ? '?' : c);
        }
        if (value.length() > MAX_LENGTH) {
            out.append("...");
        }
        return out.toString();
    }

    private LogSafe() {
    }
}
