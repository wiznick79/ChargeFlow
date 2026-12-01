package dev.chargeflow.web.auth;

import dev.chargeflow.web.auth.TokenAuthProperties.Role;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Static-token authentication. The presented token is hashed with SHA-256 and compared, in constant
 * time and against every configured hash, with the hashes of the configured tokens; only hashes live
 * in configuration. GET/HEAD/OPTIONS need role {@code read} or {@code admin}, every other method
 * needs {@code admin}. The presented token is never logged or echoed.
 */
public class TokenAuthFilter extends OncePerRequestFilter {

    private static final String PROBLEM_JSON = "application/problem+json";

    /** The default failure body: an RFC 9457 problem document. */
    static final TokenAuthFailureWriter PROBLEM_JSON_WRITER = (response, status, title, detail) -> {
        response.setContentType(PROBLEM_JSON);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"" + title + "\",\"status\":" + status
                + ",\"detail\":\"" + detail + "\"}");
    };

    private final TokenAuthProperties properties;
    private final TokenAuthFailureWriter failureWriter;
    private final AntPathMatcher matcher = new AntPathMatcher();
    private final List<byte[]> hashes;
    private final List<Set<Role>> roles;

    public TokenAuthFilter(TokenAuthProperties properties) {
        this(properties, PROBLEM_JSON_WRITER);
    }

    /** @param failureWriter writes the body of 401 and 403 answers (see {@link TokenAuthFailureWriter}) */
    public TokenAuthFilter(TokenAuthProperties properties, TokenAuthFailureWriter failureWriter) {
        this.properties = properties;
        this.failureWriter = failureWriter == null ? PROBLEM_JSON_WRITER : failureWriter;
        this.hashes = properties.tokens().stream().map(t -> HexFormat.of().parseHex(t.sha256().toLowerCase())).toList();
        this.roles = properties.tokens().stream().map(TokenAuthProperties.Token::roles).toList();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!properties.enabled() || isOpen(request)) {
            chain.doFilter(request, response);
            return;
        }
        byte[] token = presentedToken(request.getHeader("Authorization"));
        if (token == null) {
            unauthorized(response);
            return;
        }
        Set<Role> granted = rolesFor(token);
        if (granted == null) {
            unauthorized(response);
            return;
        }
        if (!allows(granted, request.getMethod())) {
            problem(response, HttpServletResponse.SC_FORBIDDEN, "Forbidden",
                    "The token does not have the role required for this request.");
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean isOpen(HttpServletRequest request) {
        String path = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && path.startsWith(context)) {
            path = path.substring(context.length());
        }
        // Never treat an ambiguous path as open: ".." or path parameters could escape an open prefix.
        if (path.contains("..") || path.contains(";") || path.contains("%")) {
            return false;
        }
        for (String pattern : properties.openPaths()) {
            if (matcher.match(pattern, path)) {
                return true;
            }
        }
        return false;
    }

    /** The raw token bytes from the header, or null when the header is absent, malformed or empty. */
    private byte[] presentedToken(String header) {
        if (header == null) {
            return null;
        }
        String scheme = properties.scheme();
        if (header.length() <= scheme.length() + 1 || !header.regionMatches(true, 0, scheme, 0, scheme.length())
                || header.charAt(scheme.length()) != ' ') {
            return null;
        }
        String credential = header.substring(scheme.length() + 1).trim();
        if (credential.isEmpty()) {
            return null;
        }
        if (!properties.base64()) {
            return credential.getBytes(StandardCharsets.UTF_8);
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(credential);
            return decoded.length == 0 ? null : decoded;
        } catch (IllegalArgumentException notBase64) {
            return null;
        }
    }

    /** Roles of the matching token; visits every configured hash so timing does not reveal a match. */
    private Set<Role> rolesFor(byte[] token) {
        byte[] presented = TokenAuthProperties.sha256(token);
        Set<Role> match = null;
        for (int i = 0; i < hashes.size(); i++) {
            if (MessageDigest.isEqual(presented, hashes.get(i))) {
                match = roles.get(i);
            }
        }
        return match;
    }

    private static boolean allows(Set<Role> granted, String method) {
        if (granted.contains(Role.ADMIN)) {
            return true;
        }
        boolean safe = HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method)
                || HttpMethod.OPTIONS.matches(method);
        return safe && granted.contains(Role.READ);
    }

    private void unauthorized(HttpServletResponse response) throws IOException {
        response.setHeader("WWW-Authenticate", properties.scheme());
        problem(response, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized",
                "A valid token is required in the Authorization header.");
    }

    private void problem(HttpServletResponse response, int status, String title, String detail)
            throws IOException {
        response.setStatus(status);
        failureWriter.write(response, status, title, detail);
    }
}
