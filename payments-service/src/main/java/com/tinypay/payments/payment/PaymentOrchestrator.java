package com.tinypay.payments.payment;

import com.tinypay.common.web.ApiException;
import com.tinypay.payments.PaymentsProperties;
import com.tinypay.payments.bank.BankConnector;
import com.tinypay.payments.bank.BankReply;
import com.tinypay.payments.bank.BankState;
import com.tinypay.payments.bank.BankTimeoutException;
import com.tinypay.payments.bank.BankUnavailableException;
import com.tinypay.payments.card.CardInput;
import com.tinypay.payments.card.CardValidator;
import com.tinypay.payments.card.CardVault;
import com.tinypay.payments.order.Order;
import com.tinypay.payments.order.OrderRepository;
import com.tinypay.payments.payment.Payment.Instrument;
import com.tinypay.payments.risk.RiskEngine;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Runs a payment from checkout to its result. Deliberately not transactional: every state change is
 * a short transaction in {@link PaymentTransitions}, and the slow bank calls happen between them.
 */
@Service
public class PaymentOrchestrator {

    private final OrderRepository orders;
    private final PaymentRepository payments;
    private final PaymentTransitions tx;
    private final BankConnector bank;
    private final CardVault vault;
    private final RiskEngine risk;
    private final PaymentsProperties properties;

    public PaymentOrchestrator(OrderRepository orders, PaymentRepository payments, PaymentTransitions tx,
            BankConnector bank, CardVault vault, RiskEngine risk, PaymentsProperties properties) {
        this.orders = orders;
        this.payments = payments;
        this.tx = tx;
        this.bank = bank;
        this.vault = vault;
        this.risk = risk;
        this.properties = properties;
    }

    public Payment payWithCard(String orderId, CardInput card, String ip) {
        Order order = payableOrder(orderId);
        String token = vault.tokenize(card);
        Payment p = tx.create(orderId, Instrument.card(token, card.last4(), CardValidator.network(card.pan()),
                vault.fingerprint(card.pan())));
        MDC.put("payment_id", p.getId());
        if (rejectedByRisk(p, order, ip)) {
            return tx.fail(p.getId(), "RISK_REJECTED", "This payment was declined for safety reasons", Actor.CHECKOUT);
        }

        BankReply reply;
        try {
            reply = bank.authorize(p.getBankReference(), p.getAmount(), vault.detokenize(token),
                    "%02d/%d".formatted(card.expMonth(), card.expYear()), card.cvv());
        } catch (BankTimeoutException e) {
            return tx.markPending(p.getId(), null, "BANK_TIMEOUT", Actor.CHECKOUT); // may have worked: never fail it
        } catch (BankUnavailableException e) {
            return tx.fail(p.getId(), "BANK_UNAVAILABLE", "The bank is not available. Please try again.",
                    Actor.CHECKOUT);
        }
        if (reply.state() != BankState.AUTHORIZED) {
            return tx.fail(p.getId(), reply.errorCode(), reply.message(), Actor.CHECKOUT);
        }
        p = tx.authorize(p.getId(), reply.bankTxnId(), Actor.CHECKOUT);
        return p.getPendingAction() == PendingAction.CAPTURE ? performCapture(p, Actor.CHECKOUT) : p;
    }

    public Payment payWithUpi(String orderId, String vpa, String ip) {
        Order order = payableOrder(orderId);
        Payment p = tx.create(orderId, Instrument.upi(vpa));
        MDC.put("payment_id", p.getId());
        if (rejectedByRisk(p, order, ip)) {
            return tx.fail(p.getId(), "RISK_REJECTED", "This payment was declined for safety reasons", Actor.CHECKOUT);
        }
        try {
            BankReply reply = bank.upiCollect(p.getBankReference(), p.getAmount(), vpa, properties.upi().expiry());
            if (reply.state() == BankState.FAILED) {
                return tx.fail(p.getId(), reply.errorCode(), reply.message(), Actor.CHECKOUT);
            }
            return tx.markPending(p.getId(), reply.bankTxnId(), "AWAITING_CUSTOMER", Actor.CHECKOUT);
        } catch (BankTimeoutException e) {
            return tx.markPending(p.getId(), null, "BANK_TIMEOUT", Actor.CHECKOUT);
        } catch (BankUnavailableException e) {
            return tx.fail(p.getId(), "BANK_UNAVAILABLE", "UPI is not available. Please try again.", Actor.CHECKOUT);
        }
    }

    /** Merchant-initiated capture of a manual order. Without a final answer the payment stays AUTHORIZED. */
    public Payment capture(String id, UUID merchantId, Long amount) {
        Payment current = payments.findByIdAndMerchantId(id, merchantId)
                .orElseThrow(() -> ApiException.notFound("payment"));
        if (amount != null && amount != current.getAmount()) {
            throw ApiException.badRequest("amount_mismatch",
                    "amount must equal the authorized amount, " + current.getAmount(), "amount");
        }
        return performCapture(tx.request(id, merchantId, PendingAction.CAPTURE), Actor.API);
    }

    public Payment voidAuth(String id, UUID merchantId, Actor actor) {
        return performVoid(tx.request(id, merchantId, PendingAction.VOID), actor);
    }

    /** Safe to repeat: the bank treats a second call with the same reference as the first one. */
    public Payment performCapture(Payment p, Actor actor) {
        try {
            return applyToAuthorized(p, bank.capture(p.getBankReference(), p.getAmount()), actor);
        } catch (BankTimeoutException | BankUnavailableException e) {
            return p; // the inquiry job finishes it
        }
    }

    public Payment performVoid(Payment p, Actor actor) {
        try {
            return applyToAuthorized(p, bank.voidAuth(p.getBankReference()), actor);
        } catch (BankTimeoutException | BankUnavailableException e) {
            return p;
        }
    }

    private Payment applyToAuthorized(Payment p, BankReply reply, Actor actor) {
        return switch (reply.state()) {
            case CAPTURED -> tx.capture(p.getId(), reply.bankTxnId(), actor);
            case VOIDED -> tx.voided(p.getId(), "released by the bank", actor);
            default -> p;
        };
    }

    private boolean rejectedByRisk(Payment p, Order order, String ip) {
        RiskEngine.Decision decision = risk.evaluate(p, order.getMaxTxnPaise(), ip);
        tx.recordRisk(p.getId(), decision.score(), decision.reasons());
        return decision.rejected();
    }

    /** A cheap early check. {@link PaymentTransitions#create} repeats it under a lock. */
    private Order payableOrder(String orderId) {
        Order order = orders.findById(orderId).orElseThrow(() -> ApiException.notFound("order"));
        if (!order.payable(Instant.now())) {
            throw ApiException.conflict("order_not_payable", "This order is already paid or has expired");
        }
        return order;
    }
}
