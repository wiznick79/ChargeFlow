package dev.chargeflow.web.auth;

import org.springframework.beans.factory.ObjectProvider;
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

    /** Uses a {@link TokenAuthFailureWriter} bean for 401/403 bodies when the service declares one. */
    @Bean
    TokenAuthFilter tokenAuthFilter(TokenAuthProperties properties, ObjectProvider<TokenAuthFailureWriter> failureWriter) {
        return new TokenAuthFilter(properties, failureWriter.getIfAvailable(() -> TokenAuthFilter.PROBLEM_JSON_WRITER));
    }

    /** Takes over registration from Boot's automatic one, to pin the order ahead of everything else. */
    @Bean
    FilterRegistrationBean<TokenAuthFilter> tokenAuthFilterRegistration(TokenAuthFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }
}
