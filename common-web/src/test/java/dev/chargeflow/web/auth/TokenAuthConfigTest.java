package dev.chargeflow.web.auth;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TokenAuthConfigTest {

    final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(TokenAuthConfig.class);
    static final String HASH = TokenAuthProperties.sha256Hex("secret");

    @Test
    void defaultsAreDisabledBearerOpenActuator() {
        runner.run(ctx -> {
            var p = ctx.getBean(TokenAuthProperties.class);
            assertThat(p.enabled()).isFalse();
            assertThat(p.scheme()).isEqualTo("Bearer");
            assertThat(p.base64()).isFalse();
            assertThat(p.openPaths()).containsExactly("/actuator/**");
            assertThat(p.tokens()).isEmpty();
            assertThat(ctx).hasSingleBean(TokenAuthFilter.class);
        });
    }

    @Test
    void enabledWithoutTokensFailsStartupWithAClearMessage() {
        runner.withPropertyValues("chargeflow.auth.enabled=true").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(messages(ctx.getStartupFailure()))
                    .contains("chargeflow.auth.enabled=true requires at least one entry in chargeflow.auth.tokens");
        });
    }

    @Test
    void aMalformedHashFailsStartup() {
        runner.withPropertyValues("chargeflow.auth.enabled=true", "chargeflow.auth.tokens[0].name=a",
                "chargeflow.auth.tokens[0].sha256=not-a-hash", "chargeflow.auth.tokens[0].roles=read").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(messages(ctx.getStartupFailure())).contains("sha256");
        });
    }

    @Test
    void unsetPlaceholderSlotsAreDroppedButHalfSetSlotsFail() {
        runner.withPropertyValues("chargeflow.auth.tokens[0].name=", "chargeflow.auth.tokens[0].sha256=",
                "chargeflow.auth.tokens[0].roles=").run(ctx ->
                assertThat(ctx.getBean(TokenAuthProperties.class).tokens()).isEmpty());
        runner.withPropertyValues("chargeflow.auth.tokens[0].name=half", "chargeflow.auth.tokens[0].sha256=")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void bindsPropertyStyleConfiguration() {
        runner.withPropertyValues("chargeflow.auth.enabled=true", "chargeflow.auth.scheme=Token",
                "chargeflow.auth.base64=true", "chargeflow.auth.open-paths=/a/**,/b",
                "chargeflow.auth.tokens[0].name=ocpi", "chargeflow.auth.tokens[0].sha256=" + HASH,
                "chargeflow.auth.tokens[0].roles=read,admin").run(ctx -> {
            var p = ctx.getBean(TokenAuthProperties.class);
            assertThat(p.enabled()).isTrue();
            assertThat(p.scheme()).isEqualTo("Token");
            assertThat(p.base64()).isTrue();
            assertThat(p.openPaths()).containsExactly("/a/**", "/b");
            assertThat(p.tokens()).singleElement().satisfies(t -> {
                assertThat(t.name()).isEqualTo("ocpi");
                assertThat(t.roles()).containsExactlyInAnyOrder(TokenAuthProperties.Role.READ, TokenAuthProperties.Role.ADMIN);
            });
        });
    }

    @Test
    void bindsEnvironmentVariableStyleConfiguration() {
        runner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("systemEnvironment", Map.of(
                        "CHARGEFLOW_AUTH_ENABLED", "true",
                        "CHARGEFLOW_AUTH_TOKENS_0_NAME", "ops",
                        "CHARGEFLOW_AUTH_TOKENS_0_SHA256", HASH,
                        "CHARGEFLOW_AUTH_TOKENS_0_ROLES", "read")))).run(ctx -> {
            var p = ctx.getBean(TokenAuthProperties.class);
            assertThat(p.enabled()).isTrue();
            assertThat(p.tokens()).singleElement().satisfies(t -> {
                assertThat(t.name()).isEqualTo("ops");
                assertThat(t.roles()).containsExactly(TokenAuthProperties.Role.READ);
            });
        });
    }

    @Test
    void aTokenAuthFailureWriterBeanIsUsedByTheFilter() {
        runner.withPropertyValues("chargeflow.auth.enabled=true", "chargeflow.auth.tokens[0].name=a",
                        "chargeflow.auth.tokens[0].sha256=" + HASH, "chargeflow.auth.tokens[0].roles=read")
                .withBean(TokenAuthFailureWriter.class, () -> (response, status, title, detail) ->
                        response.getWriter().write("custom " + status))
                .run(ctx -> {
                    var response = new MockHttpServletResponse();
                    ctx.getBean(TokenAuthFilter.class)
                            .doFilter(new MockHttpServletRequest("GET", "/x"), response, new MockFilterChain());
                    assertThat(response.getStatus()).isEqualTo(401);
                    assertThat(response.getContentAsString()).isEqualTo("custom 401");
                });
    }

    @Test
    void withoutAFailureWriterBeanTheFilterWritesProblemJson() {
        runner.withPropertyValues("chargeflow.auth.enabled=true", "chargeflow.auth.tokens[0].name=a",
                "chargeflow.auth.tokens[0].sha256=" + HASH, "chargeflow.auth.tokens[0].roles=read").run(ctx -> {
            var response = new MockHttpServletResponse();
            ctx.getBean(TokenAuthFilter.class)
                    .doFilter(new MockHttpServletRequest("GET", "/x"), response, new MockFilterChain());
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getContentType()).startsWith("application/problem+json");
        });
    }

    private static String messages(Throwable t) {
        var sb = new StringBuilder();
        for (; t != null; t = t.getCause()) {
            sb.append(t.getMessage()).append('\n');
        }
        return sb.toString();
    }
}
