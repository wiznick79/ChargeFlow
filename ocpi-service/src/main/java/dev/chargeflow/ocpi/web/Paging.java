package dev.chargeflow.ocpi.web;

import dev.chargeflow.ocpi.query.DateWindow;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

/**
 * The parameters of an OCPI paginated GET. {@code limit} defaults to 50; above the maximum of 100 it is
 * capped (OCPI: the server may return fewer objects and reports its maximum in {@code X-Limit}); 0 or
 * negative, a negative offset or an unparsable value is invalid (status 2001). Dates without an offset
 * are UTC, as OCPI specifies.
 */
public record Paging(int offset, int limit, DateWindow window) {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 100;

    public static Paging of(String offset, String limit, String dateFrom, String dateTo) {
        int off = integer("offset", offset, 0);
        int lim = integer("limit", limit, DEFAULT_LIMIT);
        if (off < 0) {
            throw new InvalidParametersException("offset must not be negative");
        }
        if (lim < 1) {
            throw new InvalidParametersException("limit must be at least 1");
        }
        Instant from = dateTime("date_from", dateFrom);
        Instant to = dateTime("date_to", dateTo);
        if (from != null && to != null && !from.isBefore(to)) {
            throw new InvalidParametersException("date_from must be before date_to");
        }
        return new Paging(off, Math.min(lim, MAX_LIMIT), new DateWindow(from, to));
    }

    private static int integer(String name, String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            throw new InvalidParametersException(name + " must be an integer");
        }
    }

    private static Instant dateTime(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.strip();
        try {
            return OffsetDateTime.parse(v).toInstant();
        } catch (DateTimeParseException withoutOffset) {
            try {
                return LocalDateTime.parse(v).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException e) {
                throw new InvalidParametersException(name + " must be an RFC 3339 date-time, e.g. 2026-01-31T12:00:00Z");
            }
        }
    }
}
