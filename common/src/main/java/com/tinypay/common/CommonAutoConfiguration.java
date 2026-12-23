package com.tinypay.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.events.Outbox;
import com.tinypay.common.events.OutboxPublisher;
import com.tinypay.common.events.Topics;
import com.tinypay.common.security.UrlGuard;
import com.tinypay.common.web.ApiExceptionHandler;
import com.tinypay.common.web.InternalClients;
import com.tinypay.common.web.GatewayTrustFilter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.web.client.RestClient;

/** Shared wiring. Each part switches on only in services that have the matching dependency. */
@AutoConfiguration(after = {JdbcClientAutoConfiguration.class, KafkaAutoConfiguration.class,
        TransactionAutoConfiguration.class, RestClientAutoConfiguration.class})
@EnableConfigurationProperties(CommonProperties.class)
public class CommonAutoConfiguration {

    @Bean
    UrlGuard urlGuard(CommonProperties properties) {
        return new UrlGuard(properties.privateHosts());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class Web {

        @Bean
        ApiExceptionHandler apiExceptionHandler() {
            return new ApiExceptionHandler();
        }

        @Bean
        FilterRegistrationBean<GatewayTrustFilter> gatewayTrustFilter(CommonProperties properties,
                ObjectMapper json) {
            var bean = new FilterRegistrationBean<>(new GatewayTrustFilter(properties.internalToken(), json));
            bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
            return bean;
        }

        @Bean
        InternalClients internalClients(RestClient.Builder builder, CommonProperties properties) {
            return new InternalClients(builder, properties.internalToken());
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({KafkaTemplate.class, JdbcClient.class})
    @EnableScheduling
    static class Messaging {

        private static final Logger log = LoggerFactory.getLogger(Messaging.class);

        @Bean
        KafkaAdmin.NewTopics tinypayTopics() {
            return new KafkaAdmin.NewTopics(Topics.ALL.stream()
                    .flatMap(t -> java.util.stream.Stream.of(t, t + "-dlt"))
                    .map(t -> TopicBuilder.name(t).partitions(3).replicas(1).build())
                    .toArray(NewTopic[]::new));
        }

        @Bean
        @ConditionalOnProperty(name = "tinypay.outbox.enabled", matchIfMissing = true)
        Outbox outbox(JdbcClient jdbc, ObjectMapper json, ObjectProvider<Tracer> tracers) {
            return new Outbox(jdbc, json, () -> {
                Tracer tracer = tracers.getIfAvailable();
                Span span = tracer == null ? null : tracer.currentSpan();
                return span == null ? null : "00-%s-%s-%s".formatted(span.context().traceId(),
                        span.context().spanId(), Boolean.TRUE.equals(span.context().sampled()) ? "01" : "00");
            });
        }

        @Bean
        @ConditionalOnProperty(name = "tinypay.outbox.enabled", matchIfMissing = true)
        OutboxPublisher outboxPublisher(JdbcClient jdbc, KafkaTemplate<String, String> kafka,
                PlatformTransactionManager transactions) {
            return new OutboxPublisher(jdbc, kafka, new TransactionTemplate(transactions));
        }

        /** Retries for about two minutes, then parks the record on the dead-letter topic. */
        @Bean
        CommonErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka, MeterRegistry metrics) {
            var deadLetters = new DeadLetterPublishingRecoverer(kafka);
            ExponentialBackOff backOff = new ExponentialBackOff(500, 2);
            backOff.setMaxInterval(20_000);
            backOff.setMaxElapsedTime(120_000);
            var handler = new DefaultErrorHandler((record, e) -> {
                log.error("Dead-lettering {} key={} after retries", record.topic(), record.key(), e);
                metrics.counter("kafka_dead_letters_total", "topic", record.topic()).increment();
                deadLetters.accept(record, e);
            }, backOff);
            handler.addNotRetryableExceptions(IllegalArgumentException.class);
            return handler;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(LockProvider.class)
    @ConditionalOnBean(DataSource.class)
    @EnableSchedulerLock(defaultLockAtMostFor = "10m")
    static class Locks {

        @Bean
        LockProvider lockProvider(DataSource dataSource) {
            return new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
                    .withJdbcTemplate(new JdbcTemplate(dataSource)).usingDbTime().build());
        }
    }
}
