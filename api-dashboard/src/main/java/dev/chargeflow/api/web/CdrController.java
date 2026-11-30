package dev.chargeflow.api.web;

import dev.chargeflow.api.model.CdrView;
import dev.chargeflow.api.model.PageResponse;
import dev.chargeflow.api.query.CdrQueries;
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
@RequestMapping("/api/cdrs")
@Tag(name = "Charge detail records")
public class CdrController {

    private final CdrQueries cdrs;

    public CdrController(CdrQueries cdrs) {
        this.cdrs = cdrs;
    }

    @GetMapping
    @Operation(summary = "Charge detail records, newest first",
            description = "Filter by the time the session ended (from inclusive, to exclusive; ISO-8601) and optionally by station.")
    public PageResponse<CdrView> list(
            @Parameter(description = "Only CDRs of this station") @RequestParam(required = false) String stationId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @Parameter(description = "Zero-based page number") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size, 1-100") @RequestParam(defaultValue = "" + Paging.DEFAULT_SIZE) int size) {
        Paging.validate(page, size, from, to);
        return cdrs.find(stationId, from, to, page, size);
    }
}
