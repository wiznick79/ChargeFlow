package dev.chargeflow.api.web;

import java.time.Instant;

/** Shared request validation for the paginated, time-filtered endpoints. */
final class Paging {

    static final int DEFAULT_SIZE = 20;
    static final int MAX_SIZE = 100;

    static void validate(int page, int size, Instant from, Instant to) {
        if (page < 0) {
            throw new BadRequestException("page must be >= 0");
        }
        if (size < 1 || size > MAX_SIZE) {
            throw new BadRequestException("size must be between 1 and " + MAX_SIZE);
        }
        if (from != null && to != null && !from.isBefore(to)) {
            throw new BadRequestException("from must be before to");
        }
    }

    private Paging() {
    }
}
