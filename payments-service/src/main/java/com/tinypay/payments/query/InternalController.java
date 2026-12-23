package com.tinypay.payments.query;

import com.tinypay.common.web.ApiException;
import com.tinypay.payments.bank.BankReply;
import com.tinypay.payments.bank.BankState;
import com.tinypay.payments.inquiry.BankResultApplier;
import com.tinypay.payments.payment.Actor;
import com.tinypay.payments.payment.PaymentRepository;
import com.tinypay.payments.refund.RefundProcessor;
import com.tinypay.payments.refund.RefundRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Lets the settlement service reconcile our records with the bank's. */
@RestController
@RequestMapping("/internal/transactions")
public class InternalController {

    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final BankResultApplier applier;
    private final RefundProcessor refundProcessor;

    public InternalController(PaymentRepository payments, RefundRepository refunds, BankResultApplier applier,
            RefundProcessor refundProcessor) {
        this.payments = payments;
        this.refunds = refunds;
        this.applier = applier;
        this.refundProcessor = refundProcessor;
    }

    public record Txn(String reference, String type, String id, UUID merchantId, long amount, String status) {}

    public record Resolution(BankState state, String bankTxnId) {}

    @GetMapping
    List<Txn> on(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        Instant from = date.atStartOfDay(INDIA).toInstant();
        Instant to = date.plusDays(1).atStartOfDay(INDIA).toInstant();
        return Stream.concat(
                payments.createdBetween(from, to).stream().map(p -> new Txn(p.getBankReference(), "PAYMENT",
                        p.getId(), p.getMerchantId(), p.getAmount(), p.getStatus().name())),
                refunds.createdBetween(from, to).stream().map(r -> new Txn(r.getBankReference(), "REFUND",
                        r.getId(), r.getMerchantId(), r.getAmount(), r.getStatus().name()))).toList();
    }

    /** Applies the bank's final word to something we still had open. */
    @PostMapping("/{reference}/resolve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void resolve(@PathVariable String reference, @RequestBody Resolution body) {
        BankReply reply = new BankReply(body.state(), body.bankTxnId(),
                body.state() == BankState.FAILED ? "FAILED_AT_BANK" : null);
        var payment = payments.findByBankReference(reference);
        if (payment.isPresent()) {
            applier.apply(payment.get(), reply, Actor.RECON, true);
            return;
        }
        var refund = refunds.findByBankReference(reference).orElseThrow(() -> ApiException.notFound("transaction"));
        if (body.state() == BankState.NOT_FOUND) {
            refundProcessor.send(refund.getId());
        } else {
            refundProcessor.apply(refund.getId(), reply);
        }
    }
}
