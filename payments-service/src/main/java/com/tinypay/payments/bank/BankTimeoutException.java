package com.tinypay.payments.bank;

/** No usable reply. The bank may or may not have acted, so the outcome is unknown. */
public class BankTimeoutException extends RuntimeException {

    public BankTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
