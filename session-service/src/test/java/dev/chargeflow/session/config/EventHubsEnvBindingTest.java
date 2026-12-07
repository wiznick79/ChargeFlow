package dev.chargeflow.session.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves that the environment variables of deploy/helm/chargeflow/values-azure.yaml (ADR 0015) reach
 * the Kafka and Redis clients together with this service's application.yml: as real OS environment
 * variables (a {@link SystemEnvironmentPropertySource}), not as already-dotted property names.
 * The point is the map binding of spring.kafka.properties: SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG
 * must become the client key "sasl.jaas.config", and the yml's producer.properties must survive.
 */
class EventHubsEnvBindingTest {

    private static final String JAAS = "org.apache.kafka.common.security.plain.PlainLoginModule required "
            + "username=\"$ConnectionString\" password=\"Endpoint=sb://ns.servicebus.windows.net/;"
            + "SharedAccessKeyName=app;SharedAccessKey=abc+def/ghi=\";";

    private static Map<String, Object> azureEnv() {
        Map<String, Object> env = new HashMap<>();
        env.put("KAFKA_BOOTSTRAP_SERVERS", "ns.servicebus.windows.net:9093");
        env.put("SPRING_KAFKA_PROPERTIES_SECURITY_PROTOCOL", "SASL_SSL");
        env.put("SPRING_KAFKA_PROPERTIES_SASL_MECHANISM", "PLAIN");
        env.put("SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG", JAAS);
        env.put("SPRING_KAFKA_PROPERTIES_CONNECTIONS_MAX_IDLE_MS", "180000");
        env.put("SPRING_KAFKA_PROPERTIES_METADATA_MAX_AGE_MS", "180000");
        env.put("SPRING_KAFKA_ADMIN_AUTO_CREATE", "false");
        env.put("REDIS_HOST", "redis.example.com");
        env.put("REDIS_PORT", "10000");
        env.put("SPRING_DATA_REDIS_SSL_ENABLED", "true");
        env.put("SPRING_DATA_REDIS_PASSWORD", "redis-key-value");
        return env;
    }

    /** application.yml through Boot's config data loading, plus the given map as the OS environment. */
    private static ApplicationContextRunner runnerWithEnv(Map<String, Object> env) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class, DataRedisAutoConfiguration.class))
                .withInitializer(context -> context.getEnvironment().getPropertySources().replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env)))
                .withInitializer(new ConfigDataApplicationContextInitializer());
    }

    @Test
    void eventHubsEnvironmentReachesProducerConsumerAndAdminClients() {
        runnerWithEnv(azureEnv()).run(context -> {
            Map<String, Object> producer = context.getBean(DefaultKafkaProducerFactory.class).getConfigurationProperties();
            Map<String, Object> consumer = context.getBean(DefaultKafkaConsumerFactory.class).getConfigurationProperties();
            Map<String, Object> admin = context.getBean(KafkaAdmin.class).getConfigurationProperties();
            for (Map<String, Object> client : java.util.List.of(producer, consumer, admin)) {
                assertThat(client)
                        .containsEntry("security.protocol", "SASL_SSL")
                        .containsEntry("sasl.mechanism", "PLAIN")
                        .containsEntry("sasl.jaas.config", JAAS)
                        .containsEntry("connections.max.idle.ms", "180000")
                        .containsEntry("metadata.max.age.ms", "180000")
                        // no stray keys with underscores from a wrong map-key conversion
                        .doesNotContainKeys("security_protocol", "sasl_jaas_config", "SASL_JAAS_CONFIG");
                assertThat(String.valueOf(client.get("bootstrap.servers"))).contains("ns.servicebus.windows.net:9093");
            }
            // The yml's producer settings are still applied next to the env-supplied ones.
            assertThat(producer).containsEntry("enable.idempotence", "true").containsEntry("acks", "all");
            assertThat(consumer).containsEntry("group.id", "session-service");
            // Topics are not sent to the broker at startup (Event Hubs topics come from Terraform).
            assertThat(ReflectionTestUtils.getField(context.getBean(KafkaAdmin.class), "autoCreate")).isEqualTo(false);
        });
    }

    @Test
    void redisEnvironmentBindsTlsPortAndPassword() {
        runnerWithEnv(azureEnv()).run(context -> {
            DataRedisProperties redis = context.getBean(DataRedisProperties.class);
            assertThat(redis.getHost()).isEqualTo("redis.example.com");
            assertThat(redis.getPort()).isEqualTo(10000);
            assertThat(redis.getPassword()).isEqualTo("redis-key-value");
            assertThat(redis.getSsl().isEnabled()).isTrue();
        });
    }

    /** Guard: without the Azure environment the local (kind/compose) behavior is unchanged. */
    @Test
    void withoutAzureEnvironmentTopicsAreStillCreatedAndNoSaslIsConfigured() {
        runnerWithEnv(Map.of()).run(context -> {
            KafkaAdmin admin = context.getBean(KafkaAdmin.class);
            assertThat(ReflectionTestUtils.getField(admin, "autoCreate")).isEqualTo(true);
            assertThat(admin.getConfigurationProperties()).doesNotContainKeys("security.protocol", "sasl.jaas.config");
            DataRedisProperties redis = context.getBean(DataRedisProperties.class);
            assertThat(redis.getPort()).isEqualTo(6379);
            assertThat(redis.getSsl().isEnabled()).isFalse();
        });
    }
}
