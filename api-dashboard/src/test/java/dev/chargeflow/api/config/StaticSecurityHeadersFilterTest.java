package dev.chargeflow.api.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class StaticSecurityHeadersFilterTest {

    private MockHttpServletResponse run(String uri) throws Exception {
        var request = new MockHttpServletRequest("GET", uri);
        request.setRequestURI(uri);
        var response = new MockHttpServletResponse();
        new StaticSecurityHeadersFilter().doFilter(request, response, new MockFilterChain());
        return response;
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/index.html", "/app.js", "/style.css"})
    void staticDashboardFilesGetTheSecurityHeaders(String uri) throws Exception {
        var response = run(uri);
        assertThat(response.getHeader("Content-Security-Policy")).isEqualTo("default-src 'self'; frame-ancestors 'none'");
        assertThat(response.getHeader("X-Frame-Options")).isEqualTo("DENY");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/stations", "/actuator/health", "/swagger-ui.html", "/app.jsx", "/style.css.map",
            "/index.html/x"})
    void everyOtherPathIsLeftAlone(String uri) throws Exception {
        var response = run(uri);
        assertThat(response.getHeader("Content-Security-Policy")).isNull();
        assertThat(response.getHeader("X-Frame-Options")).isNull();
        assertThat(response.getHeader("X-Content-Type-Options")).isNull();
        assertThat(response.getHeader("Referrer-Policy")).isNull();
    }
}
