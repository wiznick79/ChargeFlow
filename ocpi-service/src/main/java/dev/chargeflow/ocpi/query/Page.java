package dev.chargeflow.ocpi.query;

import java.util.List;

/** One page of rows and the number of rows that match the query. */
public record Page<T>(List<T> items, long total) {
}
