package com.tinypay.payments.bank;

/** UNKNOWN means we could not find out; NOT_FOUND means the bank says it has no such transaction. */
public enum BankState { PENDING, AUTHORIZED, CAPTURED, VOIDED, PROCESSED, FAILED, NOT_FOUND, UNKNOWN }
