package com.tinypay.payments.payment;

/** Who caused a state change, for the audit trail. */
public enum Actor { API, CHECKOUT, INQUIRY_JOB, EXPIRY_JOB, RECON, BANK_CALLBACK, REFUND_WORKER }
