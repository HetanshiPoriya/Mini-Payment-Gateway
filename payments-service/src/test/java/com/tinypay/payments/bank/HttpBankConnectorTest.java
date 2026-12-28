package com.tinypay.payments.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.tinypay.common.web.InternalClients;
import com.tinypay.payments.PaymentsProperties;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.client.RestClient;

/** Checks how real network failures are read, because PENDING or FAILED depends on it. */
class HttpBankConnectorTest {

    HttpServer server;
    final AtomicInteger calls = new AtomicInteger();
    volatile int status = 200;
    volatile long delayMs;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"bank_txn_id\":\"B1\",\"status\":\"AUTHORIZED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsFailuresCorrectly() {
        BankConnector bank = connector(server.getAddress().getPort());
        assertThat(authorize(bank).state()).isEqualTo(BankState.AUTHORIZED);
        status = 503;
        assertThatThrownBy(() -> authorize(bank)).isInstanceOf(BankUnavailableException.class);
        status = 500;
        assertThatThrownBy(() -> authorize(bank)).as("a 500 may come after the charge")
                .isInstanceOf(BankTimeoutException.class);
        status = 200;
        delayMs = 1000;
        assertThatThrownBy(() -> authorize(bank)).isInstanceOf(BankTimeoutException.class);
        assertThat(calls).as("money calls are never retried").hasValue(4);
    }

    @Test
    void refusedConnectionIsSafeToFail() {
        int port = server.getAddress().getPort();
        server.stop(0);
        assertThatThrownBy(() -> authorize(connector(port))).isInstanceOf(BankUnavailableException.class);
    }

    @Test
    void statusIsRetriedAndNeverThrows() {
        BankConnector bank = connector(server.getAddress().getPort());
        status = 404;
        assertThat(bank.status("X").state()).isEqualTo(BankState.NOT_FOUND);
        calls.set(0);
        status = 500;
        assertThat(bank.status("X").state()).isEqualTo(BankState.UNKNOWN);
        assertThat(calls).hasValue(3);
    }

    @Test
    void refusedStatusInquirySaysNothingAboutThePayment() {
        BankConnector bank = connector(server.getAddress().getPort());
        for (int refused : new int[] {400, 401, 403, 429}) {
            status = refused;
            assertThat(bank.status("X").state()).as("HTTP " + refused).isEqualTo(BankState.UNKNOWN);
        }
    }

    @Test
    void circuitOpensFailsFastAndRecovers() throws Exception {
        BankConnector bank = connector(server.getAddress().getPort());
        status = 500;
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> authorize(bank)).isInstanceOf(BankTimeoutException.class);
        }
        calls.set(0);
        assertThatThrownBy(() -> authorize(bank)).isInstanceOf(BankUnavailableException.class);
        assertThat(calls).as("the bank is left alone while the circuit is open").hasValue(0);
        status = 200;
        Thread.sleep(600);
        for (int i = 0; i < 3; i++) {
            assertThat(authorize(bank).state()).isEqualTo(BankState.AUTHORIZED);
        }
    }

    private static BankReply authorize(BankConnector bank) {
        return bank.authorize("R", 100, "4111111111111111", "12/2035", "123");
    }

    private static BankConnector connector(int port) {
        var mapper = Jackson2ObjectMapperBuilder.json()
                .propertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE).build();
        var clients = new InternalClients(RestClient.builder().messageConverters(c -> {
            c.removeIf(MappingJackson2HttpMessageConverter.class::isInstance);
            c.add(new MappingJackson2HttpMessageConverter(mapper));
        }), "x");
        var properties = new PaymentsProperties("", "", "", null, null, 0,
                new PaymentsProperties.Bank("http://127.0.0.1:" + port, "key", "", Duration.ofMillis(400)),
                null, null, null, null);
        var breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom().slidingWindowSize(10)
                .minimumNumberOfCalls(10).failureRateThreshold(50).permittedNumberOfCallsInHalfOpenState(3)
                .waitDurationInOpenState(Duration.ofMillis(500)).build());
        var retries = RetryRegistry.of(RetryConfig.custom().maxAttempts(3).waitDuration(Duration.ofMillis(10)).build());
        return new HttpBankConnector(clients, properties, breakers, BulkheadRegistry.ofDefaults(), retries,
                new SimpleMeterRegistry());
    }
}
