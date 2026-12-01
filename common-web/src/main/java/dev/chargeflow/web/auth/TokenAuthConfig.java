package dev.chargeflow.web.auth;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Opt-in with {@code @Import(TokenAuthConfig.class)}. The filter is always registered, runs first,
 * and does nothing unless {@code chargeflow.auth.enabled=true}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TokenAuthProperties.class)
public class TokenAuthConfig {

    @Bean
    TokenAuthFilter tokenAuthFilter(TokenAuthProperties properties) {
        return new TokenAuthFilter(properties);
    }

    /** Takes over registration from Boot's automatic one, to pin the order ahead of everything else. */
    @Bean
    FilterRegistrationBean<TokenAuthFilter> tokenAuthFilterRegistration(TokenAuthFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }
}
