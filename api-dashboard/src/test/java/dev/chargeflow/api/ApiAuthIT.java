package dev.chargeflow.api;

import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The API with token authentication switched on: only the actuator is open, docs included are not. */
@SpringBootTest(properties = {
        "spring.flyway.enabled=false",
        "chargeflow.auth.enabled=true"})
@AutoConfigureMockMvc
@AutoConfigureMetrics
@AutoConfigureTracing
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ApiAuthIT extends AbstractApiAuthIT {

    @Test
    void anomaliesNeedATokenToo() throws Exception {
        mvc.perform(get("/api/anomalies"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        mvc.perform(get("/api/anomalies").header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isOk());
    }

    @Test
    void apiRequiresAToken() throws Exception {
        mvc.perform(get("/api/stations"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        mvc.perform(get("/api/stations").header("Authorization", "Bearer wrong"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aReadTokenGetsTheApi() throws Exception {
        mvc.perform(get("/api/stations").header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isOk());
    }

    @Test
    void aReadTokenCannotWrite() throws Exception {
        mvc.perform(post("/api/stations").header("Authorization", "Bearer " + READ_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    @Test
    void healthProbesAreOpen() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
    }

    @Test
    void swaggerAndApiDocsAreBehindTheToken() throws Exception {
        mvc.perform(get("/swagger-ui.html")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v3/api-docs").header("Authorization", "Bearer " + READ_TOKEN)).andExpect(status().isOk());
    }

    @Test
    void theStaticDashboardIsBehindTheTokenToo() throws Exception {
        mvc.perform(get("/index.html")).andExpect(status().isUnauthorized());
    }
}
