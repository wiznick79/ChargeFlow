package dev.chargeflow.api.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * Security headers for the static dashboard files only. The page loads nothing from other origins, so
 * {@code default-src 'self'} is enough. Exact path match: no other path (API, actuator, docs) is touched.
 */
public class StaticSecurityHeadersFilter extends OncePerRequestFilter {

    private static final Set<String> STATIC_PATHS = Set.of("/", "/index.html", "/app.js", "/style.css");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (STATIC_PATHS.contains(request.getRequestURI())) {
            response.setHeader("Content-Security-Policy", "default-src 'self'");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Referrer-Policy", "no-referrer");
        }
        chain.doFilter(request, response);
    }
}
