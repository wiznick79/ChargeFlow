package dev.chargeflow.billing.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaListenerThreadsTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class))
            .withPropertyValues("spring.threads.virtual.enabled=true");

    @Test
    void listenerContainersPollOnPlatformThreadsWhenVirtualThreadsAreEnabled() {
        contextRunner.withUserConfiguration(KafkaListenerThreads.class).run(context ->
                assertThat(listenerThreadIsVirtual(context)).isFalse());
    }

    /** Guards the test above: without the customizer, Spring Boot gives the listeners virtual threads. */
    @Test
    void springBootAloneUsesVirtualListenerThreads() {
        contextRunner.run(context -> assertThat(listenerThreadIsVirtual(context)).isTrue());
    }

    private static boolean listenerThreadIsVirtual(ApplicationContext context) throws Exception {
        var factory = context.getBean("kafkaListenerContainerFactory", ConcurrentKafkaListenerContainerFactory.class);
        var container = factory.createContainer("any-topic");
        AsyncTaskExecutor executor = container.getContainerProperties().getListenerTaskExecutor();
        assertThat(executor).isNotNull();
        return executor.submitCompletable(() -> Thread.currentThread().isVirtual()).get(5, TimeUnit.SECONDS);
    }
}
