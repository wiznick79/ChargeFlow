package dev.chargeflow.session.auth;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.regex.Pattern;

/** Operator endpoint to create or rotate a station's secret; requires role {@code admin} when auth is on. */
@RestController
@RequestMapping("/admin/stations")
public class StationAdminController {

    private static final Pattern STATION_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private final StationCredentialService credentials;

    public StationAdminController(StationCredentialService credentials) {
        this.credentials = credentials;
    }

    public record CredentialResponse(String stationId, String secret) {
    }

    /** Returns the new secret, exactly once. A second call replaces it (the old secret stops working). */
    @PutMapping("/{stationId}/credential")
    public ResponseEntity<CredentialResponse> issue(@PathVariable String stationId) {
        if (!STATION_ID.matcher(stationId).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "stationId must be 1-64 characters of letters, digits, '.', '_' or '-'");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new CredentialResponse(stationId, credentials.issue(stationId)));
    }
}
