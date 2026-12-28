package com.tinypay.payments.bank;

import com.tinypay.common.web.InternalClients;
import com.tinypay.payments.PaymentsProperties;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Calls the bank over HTTP. The important job here is telling two failures apart: "it never got
 * there", which is safe to fail, and "we do not know", which must become PENDING.
 *
 * <p>Calls that move money are never retried. Only the read-only status call is.
 */
@Component
public class HttpBankConnector implements BankConnector {

    private static final Logger log = LoggerFactory.getLogger(HttpBankConnector.class);

    private final RestClient http;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;
    private final Retry statusRetry;
    private final MeterRegistry metrics;

    public HttpBankConnector(InternalClients clients, PaymentsProperties properties, CircuitBreakerRegistry breakers,
            BulkheadRegistry bulkheads, RetryRegistry retries, MeterRegistry metrics) {
        this.http = clients.create(properties.bank().url(), properties.bank().apiKey(), properties.bank().timeout());
        this.breaker = breakers.circuitBreaker("bank");
        this.bulkhead = bulkheads.bulkhead("bank");
        this.statusRetry = retries.retry("bank-status");
        this.metrics = metrics;
    }

    private record Txn(String bankTxnId, String status, String errorCode) {

        BankReply toReply() {
            return new BankReply(BankState.valueOf(status), bankTxnId, errorCode);
        }
    }

    @Override
    public BankReply authorize(String reference, long amount, String pan, String expiry, String cvv) {
        return post("authorize", "/bank/card/authorize",
                Map.of("reference", reference, "amount", amount, "pan", pan, "expiry", expiry, "cvv", cvv));
    }

    @Override
    public BankReply capture(String reference, long amount) {
        return post("capture", "/bank/card/capture", Map.of("reference", reference, "amount", amount));
    }

    @Override
    public BankReply voidAuth(String reference) {
        return post("void", "/bank/card/void", Map.of("reference", reference));
    }

    @Override
    public BankReply refund(String refundReference, String bankTxnId, long amount) {
        return post("refund", "/bank/refunds",
                Map.of("refund_reference", refundReference, "bank_txn_id", bankTxnId, "amount", amount));
    }

    @Override
    public BankReply upiCollect(String reference, long amount, String vpa, Duration expiry) {
        return post("upi_collect", "/bank/upi/collect", Map.of("reference", reference, "amount", amount, "vpa", vpa,
                "expires_in_seconds", expiry.toSeconds()));
    }

    @Override
    public BankReply status(String reference) {
        try {
            return statusRetry.executeSupplier(() -> call("status", () -> {
                try {
                    return http.get().uri("/bank/transactions/{ref}", reference).retrieve().body(Txn.class).toReply();
                } catch (HttpClientErrorException.NotFound e) {
                    return BankReply.of(BankState.NOT_FOUND);
                } catch (HttpClientErrorException e) {
                    // Our question was refused, which says nothing about the payment: it may have gone through.
                    log.error("The bank refused a status inquiry with HTTP {}", e.getStatusCode().value());
                    return BankReply.of(BankState.UNKNOWN);
                }
            }));
        } catch (BankTimeoutException | BankUnavailableException e) {
            return BankReply.of(BankState.UNKNOWN);
        }
    }

    private BankReply post(String operation, String path, Map<String, ?> body) {
        return call(operation, () -> http.post().uri(path).body(body).retrieve().body(Txn.class).toReply());
    }

    private BankReply call(String operation, Supplier<BankReply> request) {
        long start = System.nanoTime();
        String outcome = "ok";
        try {
            return bulkhead.executeSupplier(() -> breaker.executeSupplier(() -> translate(request)));
        } catch (CallNotPermittedException e) {
            outcome = "circuit_open";
            throw new BankUnavailableException("Circuit breaker is open", e);
        } catch (BulkheadFullException e) {
            outcome = "bulkhead_full";
            throw new BankUnavailableException("Too many bank calls in progress", e);
        } catch (BankTimeoutException e) {
            outcome = "timeout";
            throw e;
        } catch (BankUnavailableException e) {
            outcome = "unavailable";
            throw e;
        } finally {
            metrics.counter("bank_calls_total", "operation", operation, "outcome", outcome).increment();
            metrics.timer("bank_latency_seconds", "operation", operation)
                    .record(Duration.ofNanos(System.nanoTime() - start));
        }
    }

    private static BankReply translate(Supplier<BankReply> request) {
        try {
            return request.get();
        } catch (HttpServerErrorException.ServiceUnavailable e) {
            throw new BankUnavailableException("The bank refused the request", e); // documented as "not processed"
        } catch (HttpClientErrorException e) {
            log.error("The bank refused our request with HTTP {}. Check the API key and request format.",
                    e.getStatusCode().value());
            return new BankReply(BankState.FAILED, null, "BANK_REJECTED");
        } catch (RestClientException e) {
            if (neverConnected(e)) {
                throw new BankUnavailableException("Could not connect to the bank", e);
            }
            throw new BankTimeoutException("No usable reply from the bank", e);
        }
    }

    private static boolean neverConnected(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException
                    || t instanceof UnresolvedAddressException || t instanceof UnknownHostException) {
                return true;
            }
        }
        return false;
    }
}
