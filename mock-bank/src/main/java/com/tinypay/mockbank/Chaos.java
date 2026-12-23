package com.tinypay.mockbank;

import com.tinypay.common.web.ApiException;
import com.tinypay.mockbank.MockBankApplication.BankProperties;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/** Misbehaviour that can be switched on at runtime. */
@Component
public class Chaos {

    /**
     * @param failureRate share of calls refused with 503 before anything is processed
     * @param timeoutRate share of calls that get no reply in time
     * @param latencyMs   delay added to every call
     */
    public record Settings(double failureRate, double timeoutRate, long latencyMs) {}

    private final BankProperties properties;
    private volatile Settings settings = new Settings(0, 0, 0);

    public Chaos(BankProperties properties) {
        this.properties = properties;
    }

    public Settings settings() {
        return settings;
    }

    public void update(Settings next) {
        settings = next;
    }

    /** Runs a bank operation with the current misbehaviour applied. */
    public <T> T around(Supplier<T> operation) {
        return around(operation, false);
    }

    /**
     * @param loseReply always process the operation but reply too late. The caller has been charged
     *                  and does not know it, which is the case status inquiry exists for.
     */
    public <T> T around(Supplier<T> operation, boolean loseReply) {
        Settings s = settings;
        sleep(s.latencyMs());
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (random.nextDouble() < s.failureRate()) {
            throw new ApiException(503, "BANK_DOWN", "not_processed", "The bank did not accept the request", null);
        }
        if (loseReply) {
            return late(operation);
        }
        if (random.nextDouble() < s.timeoutRate()) {
            if (random.nextBoolean()) {
                return late(operation);
            }
            sleep(properties.timeoutHold().toMillis());
            throw new ApiException(504, "BANK_TIMEOUT", "not_processed", "The request was lost", null);
        }
        return operation.get();
    }

    private <T> T late(Supplier<T> operation) {
        T result = operation.get();
        sleep(properties.timeoutHold().toMillis());
        return result;
    }

    private static void sleep(long millis) {
        if (millis > 0) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
