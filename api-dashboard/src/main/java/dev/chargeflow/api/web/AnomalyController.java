package dev.chargeflow.api.web;

import dev.chargeflow.api.model.AnomalyView;
import dev.chargeflow.api.model.PageResponse;
import dev.chargeflow.api.query.AnomalyQueries;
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
@RequestMapping("/api/anomalies")
@Tag(name = "Anomalies")
public class AnomalyController {

    private final AnomalyQueries anomalies;

    public AnomalyController(AnomalyQueries anomalies) {
        this.anomalies = anomalies;
    }

    @GetMapping
    @Operation(summary = "Findings of the transaction anomaly rules, newest first",
            description = "Filter by rule and by the time the finding was recorded (from inclusive, to exclusive; ISO-8601).")
    public PageResponse<AnomalyView> list(
            @Parameter(description = "Only findings of this rule, e.g. IMPLAUSIBLE_POWER, OVERLAPPING_CARD_USE, IDLE_ZERO_ENERGY")
            @RequestParam(required = false) String rule,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @Parameter(description = "Zero-based page number") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size, 1-100") @RequestParam(defaultValue = "" + Paging.DEFAULT_SIZE) int size) {
        Paging.validate(page, size, from, to);
        return anomalies.find(rule, from, to, page, size);
    }
}
