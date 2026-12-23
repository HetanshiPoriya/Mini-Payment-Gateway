package com.tinypay.ledger;

import com.tinypay.common.Headers;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class LedgerController {

    private final LedgerService ledger;

    public LedgerController(LedgerService ledger) {
        this.ledger = ledger;
    }

    public record Balance(long balance, String currency) {}

    public record Invariants(boolean ok, List<LedgerService.Violation> violations) {}

    /** What TinyPay owes the merchant right now. Negative means the merchant owes TinyPay. */
    @GetMapping({"/v1/balance", "/dashboard/balance"})
    Balance balance(@RequestHeader(Headers.MERCHANT_ID) UUID merchant) {
        return new Balance(ledger.balance(Accounts.merchant(merchant)), "INR");
    }

    @GetMapping("/admin/ledger/invariants")
    Invariants invariants() {
        var violations = ledger.checkInvariants();
        return new Invariants(violations.isEmpty(), violations);
    }

    @GetMapping("/admin/ledger/entries/{sourceId}")
    List<LedgerService.EntryView> entries(@PathVariable String sourceId) {
        return ledger.entriesFor(sourceId);
    }
}
