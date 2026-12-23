package com.tinypay.payments.upi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.Hmac;
import com.tinypay.common.web.ApiException;
import com.tinypay.payments.PaymentsProperties;
import com.tinypay.payments.bank.BankReply;
import com.tinypay.payments.bank.BankState;
import com.tinypay.payments.inquiry.BankResultApplier;
import com.tinypay.payments.payment.Actor;
import com.tinypay.payments.payment.PaymentRepository;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Where the UPI switch reports the customer's decision. The signature is the only thing we trust. */
@RestController
public class UpiCallbackController {

    private static final long MAX_AGE_SECONDS = 300;

    private final PaymentsProperties properties;
    private final PaymentRepository payments;
    private final BankResultApplier applier;
    private final ObjectMapper json;

    public UpiCallbackController(PaymentsProperties properties, PaymentRepository payments, BankResultApplier applier,
            ObjectMapper json) {
        this.properties = properties;
        this.payments = payments;
        this.applier = applier;
        this.json = json;
    }

    @PostMapping("/internal/bank/upi-callback")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void callback(@RequestHeader("X-Bank-Timestamp") long timestamp, @RequestHeader("X-Bank-Signature") String signature,
            @RequestBody String body) throws JsonProcessingException {
        if (Math.abs(Instant.now().getEpochSecond() - timestamp) > MAX_AGE_SECONDS
                || !Hmac.verify(properties.bank().callbackSecret(), timestamp + "." + body, signature)) {
            throw ApiException.unauthorized("bad_signature", "The callback signature is not valid");
        }
        JsonNode txn = json.readTree(body);
        var payment = payments.findByBankReference(txn.path("reference").asText())
                .orElseThrow(() -> ApiException.notFound("payment"));
        if (txn.path("amount").asLong() != payment.getAmount()) {
            throw ApiException.badRequest("amount_mismatch", "The amount does not match the payment", "amount");
        }
        applier.apply(payment, new BankReply(BankState.valueOf(txn.path("status").asText()),
                txn.path("bank_txn_id").asText(), txn.path("error_code").asText(null)), Actor.BANK_CALLBACK, false);
    }
}
