package dev.chargeflow.web.auth;

import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * Writes the body of a 401 or 403 answer of {@link TokenAuthFilter}. Optional: a service that needs its
 * own error format (OCPI answers with its JSON envelope) declares one bean of this type; without one the
 * filter writes {@code application/problem+json}. The filter has already set the status and, for 401,
 * the {@code WWW-Authenticate} header; the writer sets the content type and writes the body. It must not
 * echo anything from the request (the presented token in particular).
 */
@FunctionalInterface
public interface TokenAuthFailureWriter {

    void write(HttpServletResponse response, int status, String title, String detail) throws IOException;
}
