package com.tinypay.payments.bank;

import java.time.Duration;

/** Everything we ask of a bank. A second bank would be another implementation. */
public interface BankConnector {

    BankReply authorize(String reference, long amount, String pan, String expiry, String cvv);

    BankReply capture(String reference, long amount);

    BankReply voidAuth(String reference);

    BankReply refund(String refundReference, String bankTxnId, long amount);

    BankReply upiCollect(String reference, long amount, String vpa, Duration expiry);

    /** Read-only, so it is safe to repeat. Never throws: no answer comes back as UNKNOWN. */
    BankReply status(String reference);
}
