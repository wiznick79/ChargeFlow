package dev.chargeflow.api;

import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Token auth on, with the static dashboard files added to the open paths (as the cluster configures it). */
@SpringBootTest(properties = {
        "spring.flyway.enabled=false",
        "chargeflow.auth.enabled=true",
        "chargeflow.auth.open-paths=/actuator/**,/,/index.html,/app.js,/style.css"})
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ApiAuthOpenStaticIT extends AbstractApiAuthIT {

    @Test
    void theStaticFilesAreOpenWithSecurityHeaders() throws Exception {
        for (String path : new String[] {"/", "/index.html", "/app.js", "/style.css"}) {
            mvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'"))
                    .andExpect(header().string("X-Frame-Options", "DENY"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string("Referrer-Policy", "no-referrer"));
        }
    }

    @Test
    void theApiStillNeedsAToken() throws Exception {
        mvc.perform(get("/api/stations")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/stats/summary")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/stations").header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Content-Security-Policy"));
    }

    @Test
    void actuatorEnvIsNotExposed() throws Exception {
        int status = mvc.perform(get("/actuator/env")).andReturn().getResponse().getStatus();
        assertThat(HttpStatus.valueOf(status).is2xxSuccessful()).isFalse();
    }

    @Test
    void lookAlikeAndTraversalPathsNeverBecomeOpen() throws Exception {
        for (String path : new String[] {"/app.jsx", "/style.css.map", "/index.html/x", "/app.js/..;/api/stations",
                "/%2e%2e/api/stations"}) {
            // exactly 401 with the challenge header: the auth filter rejected it, it did not merely 404
            var response = mvc.perform(get(URI.create(path))).andReturn().getResponse();
            assertThat(response.getStatus()).as(path).isEqualTo(401);
            assertThat(response.getHeader("WWW-Authenticate")).as(path).isNotNull();
        }
    }
}
