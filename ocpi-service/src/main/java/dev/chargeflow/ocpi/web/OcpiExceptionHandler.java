package dev.chargeflow.ocpi.web;

import dev.chargeflow.ocpi.model.OcpiResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Every error as the OCPI envelope. Bad parameters are HTTP 200 with status 2001 (OCPI: a request that
 * reaches the OCPI layer is answered with an OCPI status, not an HTTP error); an unknown location is
 * HTTP 404 (OCPI: a GET of a resource that does not exist) with status 2003.
 */
@RestControllerAdvice
public class OcpiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(OcpiExceptionHandler.class);

    @ExceptionHandler(InvalidParametersException.class)
    ResponseEntity<OcpiResponse<Void>> invalidParameters(InvalidParametersException e) {
        return ResponseEntity.ok(OcpiResponse.error(OcpiResponse.INVALID_PARAMETERS, e.getMessage()));
    }

    @ExceptionHandler(UnknownLocationException.class)
    ResponseEntity<OcpiResponse<Void>> unknownLocation(UnknownLocationException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(OcpiResponse.error(OcpiResponse.UNKNOWN_LOCATION, "Unknown location"));
    }

    /** Spring MVC's own errors (unknown path, wrong method, ...) keep their HTTP status. */
    @ExceptionHandler(Exception.class)
    ResponseEntity<OcpiResponse<Void>> other(Exception e) {
        if (e instanceof ErrorResponse error) {
            HttpStatus status = HttpStatus.resolve(error.getStatusCode().value());
            return ResponseEntity.status(error.getStatusCode()).body(OcpiResponse.error(OcpiResponse.CLIENT_ERROR,
                    status == null ? "Client error" : status.getReasonPhrase()));
        }
        log.error("OCPI request failed", e);
        return ResponseEntity.internalServerError()
                .body(OcpiResponse.error(OcpiResponse.SERVER_ERROR, "Internal error"));
    }
}
