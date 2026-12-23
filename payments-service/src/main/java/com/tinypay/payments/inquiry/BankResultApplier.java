package com.tinypay.payments.inquiry;

import com.tinypay.payments.PaymentsProperties;
import com.tinypay.payments.bank.BankReply;
import com.tinypay.payments.payment.Actor;
import com.tinypay.payments.payment.Payment;
import com.tinypay.payments.payment.PaymentOrchestrator;
import com.tinypay.payments.payment.PaymentStatus;
import com.tinypay.payments.payment.PaymentTransitions;
import com.tinypay.payments.payment.PendingAction;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * Applies what the bank says about a payment to our copy of it. The inquiry job, UPI callbacks and
 * reconciliation all come through here, so a result means the same however it reached us.
 */
@Component
public class BankResultApplier {

    private final PaymentTransitions tx;
    private final PaymentOrchestrator orchestrator;
    private final PaymentsProperties properties;

    public BankResultApplier(PaymentTransitions tx, PaymentOrchestrator orchestrator, PaymentsProperties properties) {
        this.tx = tx;
        this.orchestrator = orchestrator;
        this.properties = properties;
    }

    /** @param conclusive true when a missing transaction can be trusted now, as in the end-of-day report */
    public void apply(Payment p, BankReply reply, Actor actor, boolean conclusive) {
        if (p.getStatus() == PaymentStatus.CREATED) {
            p = tx.markPending(p.getId(), reply.bankTxnId(), "RECOVERED", actor);
        }
        switch (reply.state()) {
            case AUTHORIZED -> {
                Payment authorized = tx.authorize(p.getId(), reply.bankTxnId(), actor);
                if (authorized.getStatus() == PaymentStatus.AUTHORIZED) {
                    finish(authorized, actor);
                }
            }
            case CAPTURED -> tx.capture(p.getId(), reply.bankTxnId(), actor);
            case VOIDED -> {
                if (p.getStatus() == PaymentStatus.AUTHORIZED) {
                    tx.voided(p.getId(), "released by the bank", actor);
                } else {
                    tx.fail(p.getId(), "AUTH_RELEASED", "The bank released the hold", actor);
                }
            }
            case FAILED -> tx.fail(p.getId(), reply.errorCode(), reply.message(), actor);
            case NOT_FOUND -> {
                boolean oldEnough = p.getCreatedAt().plus(properties.inquiry().notFoundAfter()).isBefore(Instant.now());
                if (p.getStatus() == PaymentStatus.PENDING && (conclusive || oldEnough)) {
                    tx.fail(p.getId(), "NOT_FOUND_AT_BANK", "The bank did not receive this payment", actor);
                } else {
                    tx.postponeInquiry(p.getId());
                }
            }
            case PENDING, PROCESSED, UNKNOWN -> tx.postponeInquiry(p.getId());
        }
    }

    private void finish(Payment authorized, Actor actor) {
        if (authorized.getPendingAction() == null) {
            return; // a manual order waits for the merchant
        }
        Payment after = authorized.getPendingAction() == PendingAction.CAPTURE
                ? orchestrator.performCapture(authorized, actor)
                : orchestrator.performVoid(authorized, actor);
        if (after.getStatus() == PaymentStatus.AUTHORIZED) {
            tx.postponeInquiry(after.getId());
        }
    }
}
