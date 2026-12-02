package dev.chargeflow.api.config;

import dev.chargeflow.api.query.AnomalyQueries;
import dev.chargeflow.api.query.CdrQueries;
import dev.chargeflow.api.query.SessionQueries;
import dev.chargeflow.api.query.StationReader;
import dev.chargeflow.api.query.StatsQueries;
import dev.chargeflow.web.auth.TokenAuthConfig;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration
@Import(TokenAuthConfig.class)
public class ApiConfig {

    @Bean
    StationReader stationReader(StringRedisTemplate redis) {
        return new StationReader(redis);
    }

    @Bean
    SessionQueries sessionQueries(JdbcClient jdbc) {
        return new SessionQueries(jdbc);
    }

    @Bean
    CdrQueries cdrQueries(JdbcClient jdbc) {
        return new CdrQueries(jdbc);
    }

    @Bean
    AnomalyQueries anomalyQueries(JdbcClient jdbc) {
        return new AnomalyQueries(jdbc);
    }

    @Bean
    StatsQueries statsQueries(JdbcClient jdbc, StationReader stations) {
        return new StatsQueries(jdbc, stations);
    }

    @Bean
    StaticSecurityHeadersFilter staticSecurityHeadersFilter() {
        return new StaticSecurityHeadersFilter();
    }

    @Bean
    OpenAPI openApi() {
        return new OpenAPI().info(new Info()
                .title("ChargeFlow API")
                .version("0.1.0")
                .description("Read-only API over charging stations (live state), sessions and charge detail "
                        + "records. Timestamps are ISO-8601 UTC; money is a decimal number with its currency."));
    }
}
