package com.tinypay.mockbank;

import com.tinypay.common.web.ApiException;
import com.tinypay.mockbank.BankLedger.Txn;
import com.tinypay.mockbank.BankLedger.UpiPlan;
import com.tinypay.mockbank.MockBankApplication.BankProperties;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Stands in for the issuer, card network, acquirer and UPI switch. */
@RestController
public class BankController {

    private static final Map<String, String> FIXED_DECLINES = Map.of(
            "4000000000000002", "INSUFFICIENT_FUNDS",
            "4000000000000069", "EXPIRED_CARD");
    private static final String NO_REPLY_CARD = "4000000000000119";
    private static final java.util.Set<String> ALWAYS_APPROVED =
            java.util.Set.of("4111111111111111", "5555555555554444", "4000000000003220");

    private final BankLedger ledger;
    private final Chaos chaos;
    private final BankProperties properties;

    public BankController(BankLedger ledger, Chaos chaos, BankProperties properties) {
        this.ledger = ledger;
        this.chaos = chaos;
        this.properties = properties;
    }

    public record Authorize(@NotBlank String reference, @Positive long amount, @NotBlank String pan,
                            @NotBlank String cvv, @NotBlank String expiry) {}

    public record Capture(@NotBlank String reference, @Positive long amount) {}

    public record VoidAuth(@NotBlank String reference) {}

    public record Refund(@NotBlank String refundReference, @NotBlank String bankTxnId, @Positive long amount) {}

    public record Collect(@NotBlank String reference, @Positive long amount, @NotBlank String vpa,
                          @Positive long expiresInSeconds) {}

    public record Payout(@NotBlank String settlementReference, @NotBlank String account, @NotBlank String ifsc,
                         @Positive long amount) {}

    public record ChaosRequest(@DecimalMin("0") @DecimalMax("1") double failureRate,
                               @DecimalMin("0") @DecimalMax("1") double timeoutRate,
                               @Min(0) @Max(60_000) long latencyMs) {}

    public record Tamper(Long amount, String status, boolean delete) {}

    @PostMapping("/bank/card/authorize")
    Txn authorize(@Valid @RequestBody Authorize r) {
        String error = FIXED_DECLINES.get(r.pan());
        boolean loseReply = NO_REPLY_CARD.equals(r.pan());
        if (error == null && !loseReply && !ALWAYS_APPROVED.contains(r.pan())) {
            double roll = ThreadLocalRandom.current().nextDouble();
            if (roll < properties.randomDeclineRate()) {
                error = "DO_NOT_HONOUR";
            } else if (roll < properties.randomDeclineRate() + properties.randomTimeoutRate()) {
                loseReply = true;
            }
        }
        String outcome = error;
        String masked = "****" + r.pan().substring(r.pan().length() - 4);
        return chaos.around(() -> ledger.authorize(r.reference(), r.amount(), masked, outcome), loseReply);
    }

    @PostMapping("/bank/card/capture")
    Txn capture(@Valid @RequestBody Capture r) {
        return chaos.around(() -> ledger.capture(r.reference(), r.amount()));
    }

    @PostMapping("/bank/card/void")
    Txn voidAuth(@Valid @RequestBody VoidAuth r) {
        return chaos.around(() -> ledger.voidAuth(r.reference()));
    }

    @PostMapping("/bank/refunds")
    Txn refund(@Valid @RequestBody Refund r) {
        return chaos.around(() -> ledger.refund(r.refundReference(), r.bankTxnId(), r.amount()));
    }

    @PostMapping("/bank/upi/collect")
    Txn collect(@Valid @RequestBody Collect r) {
        Duration expiry = Duration.ofSeconds(r.expiresInSeconds());
        UpiPlan plan = switch (r.vpa()) {
            case "timeout@okmock" -> new UpiPlan(null, null, expiry);
            case "failure@okmock" -> new UpiPlan("FAILED", properties.upiMinDelay().dividedBy(2), expiry);
            case "success@okmock" -> new UpiPlan("CAPTURED", customerDelay(), expiry);
            default -> new UpiPlan(ThreadLocalRandom.current().nextDouble() < properties.randomDeclineRate()
                    ? "FAILED" : "CAPTURED", customerDelay(), expiry);
        };
        return chaos.around(() -> ledger.collect(r.reference(), r.amount(), r.vpa(), plan));
    }

    @PostMapping("/bank/payouts")
    Txn payout(@Valid @RequestBody Payout r) {
        String masked = "****" + r.account().substring(Math.max(0, r.account().length() - 4));
        return chaos.around(() -> ledger.payout(r.settlementReference(), r.amount(), masked));
    }

    @GetMapping("/bank/transactions/{reference}")
    Txn status(@PathVariable String reference) {
        Txn txn = ledger.find(reference);
        if (txn == null) {
            throw ApiException.notFound("transaction");
        }
        return txn;
    }

    @GetMapping(value = "/bank/reports/{date}", produces = "text/csv")
    String report(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        StringBuilder csv = new StringBuilder("our_reference,bank_reference,type,amount,status\n");
        for (Txn t : ledger.on(date)) {
            csv.append(String.join(",", t.reference(), t.bankTxnId(), t.type(), Long.toString(t.amount()),
                    t.status())).append('\n');
        }
        return csv.toString();
    }

    @GetMapping("/admin/chaos")
    Chaos.Settings chaos() {
        return chaos.settings();
    }

    @PostMapping("/admin/chaos")
    Chaos.Settings chaos(@Valid @RequestBody ChaosRequest r) {
        chaos.update(new Chaos.Settings(r.failureRate(), r.timeoutRate(), r.latencyMs()));
        return chaos.settings();
    }

    @PostMapping("/admin/transactions/{reference}/tamper")
    void tamper(@PathVariable String reference, @RequestBody Tamper r) {
        ledger.tamper(reference, r.amount(), r.status(), r.delete());
    }

    private Duration customerDelay() {
        long min = properties.upiMinDelay().toMillis();
        long max = Math.max(min + 1, properties.upiMaxDelay().toMillis());
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(min, max));
    }
}
