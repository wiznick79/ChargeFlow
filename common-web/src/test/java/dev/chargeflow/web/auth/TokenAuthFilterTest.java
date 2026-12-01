package dev.chargeflow.web.auth;

import dev.chargeflow.web.auth.TokenAuthProperties.Role;
import dev.chargeflow.web.auth.TokenAuthProperties.Token;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class TokenAuthFilterTest {

    static final String READ_TOKEN = "read-secret-token";
    static final String ADMIN_TOKEN = "admin-secret-token";

    static TokenAuthProperties props(boolean enabled, String scheme, boolean base64) {
        return new TokenAuthProperties(enabled, scheme, base64, List.of("/actuator/**"), List.of(
                new Token("reader", TokenAuthProperties.sha256Hex(READ_TOKEN), Set.of(Role.READ)),
                new Token("admin", TokenAuthProperties.sha256Hex(ADMIN_TOKEN), Set.of(Role.ADMIN))));
    }

    record Result(MockHttpServletResponse response, MockFilterChain chain) {
        boolean passed() {
            return chain.getRequest() != null;
        }
    }

    static Result run(TokenAuthProperties p, String method, String uri, String authorization) throws Exception {
        var request = new MockHttpServletRequest(method, uri);
        request.setRequestURI(uri);
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        new TokenAuthFilter(p).doFilter(request, response, chain);
        return new Result(response, chain);
    }

    static void assertUnauthorized(Result r, String scheme) throws Exception {
        assertThat(r.passed()).isFalse();
        assertThat(r.response().getStatus()).isEqualTo(401);
        assertThat(r.response().getHeader("WWW-Authenticate")).isEqualTo(scheme);
        assertThat(r.response().getContentType()).startsWith("application/problem+json");
        assertThat(r.response().getContentAsString()).contains("\"status\":401").contains("\"title\":\"Unauthorized\"");
    }

    @Test
    void noHeaderIs401() throws Exception {
        assertUnauthorized(run(props(true, "Bearer", false), "GET", "/api/stations", null), "Bearer");
    }

    @Test
    void otherSchemeIs401() throws Exception {
        assertUnauthorized(run(props(true, "Bearer", false), "GET", "/api/stations", "Basic abc"), "Bearer");
        assertUnauthorized(run(props(true, "Token", false), "GET", "/api/stations", "Bearer " + READ_TOKEN), "Token");
    }

    @Test
    void emptyTokenIs401() throws Exception {
        assertUnauthorized(run(props(true, "Bearer", false), "GET", "/x", "Bearer "), "Bearer");
        assertUnauthorized(run(props(true, "Bearer", false), "GET", "/x", "Bearer"), "Bearer");
    }

    @Test
    void unknownTokenIs401AndIsNotEchoed() throws Exception {
        var r = run(props(true, "Bearer", false), "GET", "/x", "Bearer wrong-token-value");
        assertUnauthorized(r, "Bearer");
        assertThat(r.response().getContentAsString()).doesNotContain("wrong-token-value");
    }

    @Test
    void readTokenCanGetButNotPost() throws Exception {
        var p = props(true, "Bearer", false);
        assertThat(run(p, "GET", "/api/stations", "Bearer " + READ_TOKEN).passed()).isTrue();
        assertThat(run(p, "HEAD", "/api/stations", "Bearer " + READ_TOKEN).passed()).isTrue();
        assertThat(run(p, "OPTIONS", "/api/stations", "Bearer " + READ_TOKEN).passed()).isTrue();

        var denied = run(p, "POST", "/api/stations", "Bearer " + READ_TOKEN);
        assertThat(denied.passed()).isFalse();
        assertThat(denied.response().getStatus()).isEqualTo(403);
        assertThat(denied.response().getContentType()).startsWith("application/problem+json");
        assertThat(denied.response().getContentAsString()).contains("\"status\":403");
        assertThat(run(p, "DELETE", "/api/stations/1", "Bearer " + READ_TOKEN).response().getStatus()).isEqualTo(403);
    }

    @Test
    void adminTokenCanDoEverything() throws Exception {
        var p = props(true, "Bearer", false);
        assertThat(run(p, "POST", "/api/stations", "Bearer " + ADMIN_TOKEN).passed()).isTrue();
        assertThat(run(p, "DELETE", "/api/stations/1", "Bearer " + ADMIN_TOKEN).passed()).isTrue();
        assertThat(run(p, "GET", "/api/stations", "Bearer " + ADMIN_TOKEN).passed()).isTrue();
    }

    @Test
    void schemeIsCaseInsensitive() throws Exception {
        assertThat(run(props(true, "Bearer", false), "GET", "/x", "bearer " + READ_TOKEN).passed()).isTrue();
    }

    @Test
    void openPathsNeedNoHeader() throws Exception {
        var p = props(true, "Bearer", false);
        assertThat(run(p, "GET", "/actuator/health/liveness", null).passed()).isTrue();
        assertThat(run(p, "GET", "/actuator/health/readiness", null).passed()).isTrue();
        // a traversal must not turn an open prefix into an open back door
        assertUnauthorized(run(p, "GET", "/actuator/../api/stations", null), "Bearer");
        assertUnauthorized(run(p, "GET", "/actuator;x=/../api/stations", null), "Bearer");
    }

    @Test
    void disabledPassesEverything() throws Exception {
        var p = props(false, "Bearer", false);
        assertThat(run(p, "GET", "/api/stations", null).passed()).isTrue();
        assertThat(run(p, "POST", "/api/stations", "Bearer nonsense").passed()).isTrue();
    }

    @Test
    void base64ModeDecodesTheToken() throws Exception {
        var p = props(true, "Token", true);
        var encoded = Base64.getEncoder().encodeToString(READ_TOKEN.getBytes(StandardCharsets.UTF_8));
        assertThat(run(p, "GET", "/ocpi/versions", "Token " + encoded).passed()).isTrue();
        // the raw token is not accepted in base64 mode
        assertUnauthorized(run(p, "GET", "/ocpi/versions", "Token " + READ_TOKEN), "Token");
    }

    @Test
    void invalidBase64Is401NotAnException() throws Exception {
        var p = props(true, "Token", true);
        assertUnauthorized(run(p, "GET", "/x", "Token !!!not*base64***"), "Token");
        assertUnauthorized(run(p, "GET", "/x", "Token "), "Token");
        assertUnauthorized(run(p, "GET", "/x", "Token ===="), "Token");
    }

    @Test
    void tokenHashesAreMatchedCaseInsensitively() throws Exception {
        var upper = new TokenAuthProperties(true, "Bearer", false, List.of(), List.of(
                new Token("t", TokenAuthProperties.sha256Hex(READ_TOKEN).toUpperCase(), Set.of(Role.READ))));
        assertThat(run(upper, "GET", "/x", "Bearer " + READ_TOKEN).passed()).isTrue();
    }
    @Test
    void aFailureWriterReplacesTheProblemBodyButKeepsStatusAndChallenge() throws Exception {
        TokenAuthFailureWriter writer = (response, status, title, detail) -> {
            response.setContentType("application/json");
            response.getWriter().write("{\"custom\":" + status + ",\"title\":\"" + title + "\"}");
        };
        var request = new MockHttpServletRequest("GET", "/ocpi/versions");
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        new TokenAuthFilter(props(true, "Token", true), writer).doFilter(request, response, chain);
        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Token");
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getContentAsString()).isEqualTo("{\"custom\":401,\"title\":\"Unauthorized\"}");

        var post = new MockHttpServletRequest("POST", "/ocpi/versions");
        post.addHeader("Authorization", "Token " + Base64.getEncoder().encodeToString(READ_TOKEN.getBytes(StandardCharsets.UTF_8)));
        var forbidden = new MockHttpServletResponse();
        new TokenAuthFilter(props(true, "Token", true), writer).doFilter(post, forbidden, new MockFilterChain());
        assertThat(forbidden.getStatus()).isEqualTo(403);
        assertThat(forbidden.getContentAsString()).isEqualTo("{\"custom\":403,\"title\":\"Forbidden\"}");
    }
}
