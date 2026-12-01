package dev.chargeflow.ocpi.web;

import dev.chargeflow.ocpi.mapping.CdrMapper;
import dev.chargeflow.ocpi.model.Cdr;
import dev.chargeflow.ocpi.model.OcpiResponse;
import dev.chargeflow.ocpi.query.CdrQueries;
import io.micrometer.core.instrument.Counter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * OCPI 2.2.1 CDRs module, CPO side, sender interface (pull). CDRs of stations without a location row
 * are left out in SQL; per request they are counted ({@code ocpi_cdr_skipped_total}) and logged once
 * at WARN (ADR 0012).
 */
@RestController
@RequestMapping("/ocpi/cpo/2.2.1/cdrs")
public class CdrsController {

    private static final Logger log = LoggerFactory.getLogger(CdrsController.class);
    private static final int LOGGED_STATIONS = 10;

    private final CdrQueries cdrs;
    private final CdrMapper mapper;
    private final OcpiUrls urls;
    private final Counter skippedCounter;

    public CdrsController(CdrQueries cdrs, CdrMapper mapper, OcpiUrls urls, Counter skippedCdrCounter) {
        this.cdrs = cdrs;
        this.mapper = mapper;
        this.urls = urls;
        this.skippedCounter = skippedCdrCounter;
    }

    @GetMapping
    public ResponseEntity<OcpiResponse<List<Cdr>>> list(
            @RequestParam(name = "offset", required = false) String offset,
            @RequestParam(name = "limit", required = false) String limit,
            @RequestParam(name = "date_from", required = false) String dateFrom,
            @RequestParam(name = "date_to", required = false) String dateTo,
            HttpServletRequest request) {
        Paging paging = Paging.of(offset, limit, dateFrom, dateTo);
        var page = cdrs.find(paging.window(), paging.offset(), paging.limit());
        if (!page.skippedByStation().isEmpty()) {
            long skipped = page.skippedByStation().values().stream().mapToLong(Long::longValue).sum();
            skippedCounter.increment(skipped);
            log.warn("{} CDR(s) in the requested range have no OCPI location and are left out; stations without "
                            + "an ocpi.station_location row: {}{}", skipped,
                    page.skippedByStation().keySet().stream().limit(LOGGED_STATIONS).toList(),
                    page.skippedByStation().size() > LOGGED_STATIONS ? " (and more)" : "");
        }
        List<Cdr> data = page.items().stream().map(c -> mapper.toCdr(c.cdr(), c.location())).toList();
        return PagedResponses.of(data, page.total(), paging, urls, request);
    }
}
