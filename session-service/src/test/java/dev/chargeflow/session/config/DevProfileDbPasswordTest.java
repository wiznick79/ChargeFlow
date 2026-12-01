package dev.chargeflow.session.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.FileSystemResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Azure values keep SPRING_PROFILES_ACTIVE=dev (plan decision 13) and inject the database password
 * as the OS environment variable DB_PASSWORD (Key Vault secret db-password, ADR 0015). The dev profile
 * must not pin a literal password over it, or the services would log in with the local-development one.
 */
class DevProfileDbPasswordTest {

    /** The services with a datasource; each has an application.yml and an application-dev.yml. */
    private static final List<String> DB_MODULES =
            List.of("session-service", "billing-service", "api-dashboard", "ocpi-service", "anomaly-service");

    /** This module, through Boot's own config data loading with the dev profile active. */
    @Test
    void devProfileTakesTheDatabasePasswordFromTheEnvironment() {
        new ApplicationContextRunner()
                .withInitializer(context -> {
                    context.getEnvironment().setActiveProfiles("dev");
                    context.getEnvironment().getPropertySources().replace(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                            new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                    Map.of("DB_PASSWORD", "x")));
                })
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .run(context -> {
                    assertThat(context.getEnvironment().getActiveProfiles()).contains("dev");
                    assertThat(context.getEnvironment().getProperty("spring.datasource.password")).isEqualTo("x");
                });
    }

    /** Local runs without DB_PASSWORD keep the documented local-development password. */
    @Test
    void devProfileStillDefaultsToTheLocalPassword() {
        new ApplicationContextRunner()
                .withInitializer(context -> {
                    context.getEnvironment().setActiveProfiles("dev");
                    context.getEnvironment().getPropertySources().replace(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                            new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of()));
                })
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .run(context -> assertThat(context.getEnvironment().getProperty("spring.datasource.password"))
                        .isEqualTo("chargeflow"));
    }

    /**
     * All five database services, from their source files (tests run in the module directory): the dev
     * file layered over the base file, below the OS environment, as Boot orders them.
     */
    @ParameterizedTest
    @ValueSource(strings = {"session-service", "billing-service", "api-dashboard", "ocpi-service", "anomaly-service"})
    void everyDevProfileTakesTheDatabasePasswordFromTheEnvironment(String module) throws Exception {
        assertThat(DB_MODULES).contains(module);
        Path resources = Path.of("..", module, "src", "main", "resources");
        assertThat(resources.resolve("application-dev.yml")).exists();

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("DB_PASSWORD", "x")));
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        for (String file : List.of("application-dev.yml", "application.yml")) {   // profile file wins
            for (PropertySource<?> source : loader.load(module + "/" + file, new FileSystemResource(resources.resolve(file)))) {
                env.getPropertySources().addLast(source);
            }
        }
        assertThat(env.getProperty("spring.datasource.password")).as(module).isEqualTo("x");

        // And no other literal password line in any of its config files.
        for (String file : List.of("application-dev.yml", "application.yml")) {
            for (String line : Files.readAllLines(resources.resolve(file))) {
                if (line.strip().startsWith("password:")) {
                    assertThat(line).as(module + "/" + file).contains("${DB_PASSWORD");
                }
            }
        }
    }
}
