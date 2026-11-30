package dev.chargeflow.api.web;

import dev.chargeflow.api.model.PageResponse;
import dev.chargeflow.api.model.SessionView;
import dev.chargeflow.api.query.SessionQueries;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping("/api/sessions")
@Tag(name = "Sessions")
public class SessionController {

    private final SessionQueries sessions;

    public SessionController(SessionQueries sessions) {
        this.sessions = sessions;
    }

    @GetMapping
    @Operation(summary = "Charging sessions, newest first",
            description = "Filter by station and by start time (from inclusive, to exclusive; ISO-8601, e.g. 2026-03-01T00:00:00Z).")
    public PageResponse<SessionView> list(
            @Parameter(description = "Only sessions of this station") @RequestParam(required = false) String stationId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @Parameter(description = "Zero-based page number") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size, 1-100") @RequestParam(defaultValue = "" + Paging.DEFAULT_SIZE) int size) {
        Paging.validate(page, size, from, to);
        return sessions.find(stationId, from, to, page, size);
    }
}
