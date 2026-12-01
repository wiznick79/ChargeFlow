package dev.chargeflow.ocpi.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * OCPI 2.2.1 routing headers: a response carries the {@code X-Request-ID} and {@code X-Correlation-ID}
 * of its request. Only plain printable values (at most 255 characters) are echoed.
 */
public class RequestIdFilter extends OncePerRequestFilter {

    private static final Pattern SAFE = Pattern.compile("[\\x21-\\x7E]{1,255}");
    private static final String[] HEADERS = {"X-Request-ID", "X-Correlation-ID"};

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        for (String header : HEADERS) {
            String value = request.getHeader(header);
            if (value != null && SAFE.matcher(value).matches()) {
                response.setHeader(header, value);
            }
        }
        chain.doFilter(request, response);
    }
}
