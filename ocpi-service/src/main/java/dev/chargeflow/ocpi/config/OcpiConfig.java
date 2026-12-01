package dev.chargeflow.ocpi.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.chargeflow.ocpi.mapping.CdrMapper;
import dev.chargeflow.ocpi.mapping.LocationMapper;
import dev.chargeflow.ocpi.model.OcpiResponse;
import dev.chargeflow.ocpi.query.CdrQueries;
import dev.chargeflow.ocpi.query.LiveStations;
import dev.chargeflow.ocpi.query.LocationQueries;
import dev.chargeflow.ocpi.web.OcpiUrls;
import dev.chargeflow.ocpi.web.RequestIdFilter;
import dev.chargeflow.web.auth.TokenAuthConfig;
import dev.chargeflow.web.auth.TokenAuthFailureWriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration
@Import(TokenAuthConfig.class)
@EnableConfigurationProperties(OcpiProperties.class)
public class OcpiConfig {

    @Bean
    LiveStations liveStations(StringRedisTemplate redis) {
        return new LiveStations(redis);
    }

    @Bean
    LocationQueries locationQueries(JdbcClient jdbc) {
        return new LocationQueries(jdbc);
    }

    @Bean
    CdrQueries cdrQueries(JdbcClient jdbc) {
        return new CdrQueries(jdbc);
    }

    @Bean
    LocationMapper locationMapper(OcpiProperties properties) {
        return new LocationMapper(properties);
    }

    @Bean
    CdrMapper cdrMapper(OcpiProperties properties) {
        return new CdrMapper(properties);
    }

    @Bean
    OcpiUrls ocpiUrls(OcpiProperties properties) {
        return new OcpiUrls(properties.baseUrl());
    }

    /** CDRs left out of a response because their station has no {@code ocpi.station_location} row. */
    @Bean
    Counter skippedCdrCounter(MeterRegistry registry) {
        return Counter.builder("ocpi.cdr.skipped")
                .description("CDRs left out of OCPI responses because their station has no OCPI location")
                .register(registry);
    }

    /** 401 and 403 from the token filter carry the OCPI envelope (status_code 2000), not problem+json. */
    @Bean
    TokenAuthFailureWriter ocpiAuthFailureWriter(ObjectMapper json) {
        return (response, status, title, detail) -> {
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(json.writeValueAsString(OcpiResponse.error(OcpiResponse.CLIENT_ERROR, title)));
        };
    }

    /** Ahead of the token filter, so a 401 echoes the request ids too. */
    @Bean
    FilterRegistrationBean<RequestIdFilter> requestIdFilter() {
        var registration = new FilterRegistrationBean<>(new RequestIdFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    @Bean
    OpenAPI openApi() {
        return new OpenAPI().info(new Info()
                .title("ChargeFlow OCPI 2.2.1")
                .version("2.2.1")
                .description("OCPI 2.2.1 CPO interface, pull only: versions, Locations (sender) and CDRs (sender). "
                        + "Authorization: Token <base64 of the credentials token>. See ADR 0012."));
    }
}
