package dev.chargeflow.anomaly.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.kafka.config.ContainerCustomizer;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;

/**
 * Runs the Kafka consumer threads on platform threads, although the rest of the service (Tomcat)
 * uses virtual threads. session-service and billing-service have a copy of the same class (ADR 0013).
 *
 * <p>With {@code spring.threads.virtual.enabled}, Spring Boot runs every listener container's poll
 * loop on a virtual thread. The classic Kafka consumer is not written for that: it blocks in its own
 * NIO selector, and it logs and takes locks inside {@code synchronized} coordinator code, which pins
 * the carrier thread on JDK 21. With a CPU limit of 1 the virtual-thread scheduler has one carrier,
 * so during the rebalance after a rolling restart the consumer threads could occupy every carrier
 * while the thread they were waiting for, and Tomcat's request threads with it, never got one: the
 * pod stopped answering its probes and was killed by liveness (ADR 0009, "Operational finding").
 * A consumer is one long-lived thread per partition group, so a platform thread costs nothing here.
 */
@Configuration(proxyBeanMethods = false)
public class KafkaListenerThreads {

    @Bean
    ContainerCustomizer<Object, Object, ConcurrentMessageListenerContainer<Object, Object>> platformListenerThreads() {
        // Not virtual: SimpleAsyncTaskExecutor creates platform threads unless told otherwise.
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("kafka-");
        return container -> container.getContainerProperties().setListenerTaskExecutor(executor);
    }
}
