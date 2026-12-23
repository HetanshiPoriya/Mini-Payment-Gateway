package com.tinypay.payments.bank;

/** The request never reached the bank or was refused outright, so no money can have moved. */
public class BankUnavailableException extends RuntimeException {

    public BankUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
