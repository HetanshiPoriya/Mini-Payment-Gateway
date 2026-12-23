package com.tinypay.payments.refund;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.events.Event;
import com.tinypay.common.events.Topics;
import com.tinypay.payments.bank.BankConnector;
import com.tinypay.payments.bank.BankReply;
import com.tinypay.payments.bank.BankState;
import com.tinypay.payments.bank.BankTimeoutException;
import com.tinypay.payments.bank.BankUnavailableException;
import com.tinypay.payments.payment.PaymentRepository;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Sends refunds to the bank, outside any database transaction. */
@Component
public class RefundProcessor {

    private final RefundService service;
    private final RefundRepository refunds;
    private final PaymentRepository payments;
    private final BankConnector bank;
    private final ObjectMapper json;

    public RefundProcessor(RefundService service, RefundRepository refunds, PaymentRepository payments,
            BankConnector bank, ObjectMapper json) {
        this.service = service;
        this.refunds = refunds;
        this.payments = payments;
        this.bank = bank;
        this.json = json;
    }

    @KafkaListener(topics = Topics.REFUND_CREATED)
    void onCreated(String message) throws JsonProcessingException {
        send(json.readValue(message, Event.class).data().at("/refund/id").asText());
    }

    /** Safe to call twice: the bank recognises our refund reference. */
    public void send(String refundId) {
        Refund r = service.markSent(refundId);
        if (r == null) {
            return;
        }
        String bankTxnId = payments.findById(r.getPaymentId()).orElseThrow().getBankTxnId();
        try {
            apply(refundId, bank.refund(r.getBankReference(), bankTxnId, r.getAmount()));
        } catch (BankTimeoutException | BankUnavailableException e) {
            service.postpone(refundId);
        }
    }

    public void inquire(String refundId) {
        Refund r = refunds.findById(refundId).orElseThrow();
        BankReply reply = bank.status(r.getBankReference());
        if (reply.state() == BankState.NOT_FOUND) {
            send(refundId); // it never arrived, so send it again under the same reference
        } else {
            apply(refundId, reply);
        }
    }

    public void apply(String refundId, BankReply reply) {
        switch (reply.state()) {
            case PROCESSED -> service.processed(refundId);
            case FAILED -> service.failed(refundId, reply.errorCode());
            default -> service.postpone(refundId);
        }
    }
}
