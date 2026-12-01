package dev.chargeflow.ocpi.web;

import dev.chargeflow.ocpi.model.OcpiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

import java.util.List;

/** The headers of an OCPI paginated response: {@code X-Total-Count}, {@code X-Limit} and the next {@code Link}. */
final class PagedResponses {

    private PagedResponses() {
    }

    static <T> ResponseEntity<OcpiResponse<List<T>>> of(List<T> data, long total, Paging paging, OcpiUrls urls,
                                                       HttpServletRequest request) {
        var response = ResponseEntity.ok()
                .header("X-Total-Count", Long.toString(total))
                .header("X-Limit", Integer.toString(paging.limit()));
        long next = (long) paging.offset() + data.size();
        if (!data.isEmpty() && next < total) {
            response.header(HttpHeaders.LINK,
                    "<" + urls.nextPage(request, (int) next, paging.limit()) + ">; rel=\"next\"");
        }
        return response.body(OcpiResponse.success(data));
    }
}
