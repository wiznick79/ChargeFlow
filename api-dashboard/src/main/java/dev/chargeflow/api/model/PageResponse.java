package dev.chargeflow.api.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "One page of results")
public record PageResponse<T>(
        List<T> items,
        @Schema(description = "Zero-based page number") int page,
        @Schema(description = "Requested page size") int size,
        @Schema(description = "Total number of matching items over all pages") long totalItems,
        int totalPages) {

    public static <T> PageResponse<T> of(List<T> items, int page, int size, long totalItems) {
        int totalPages = (int) ((totalItems + size - 1) / size);
        return new PageResponse<>(items, page, size, totalItems, totalPages);
    }
}
