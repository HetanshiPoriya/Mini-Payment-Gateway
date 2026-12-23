package com.tinypay.payments.card;

/** Raw card details, held in memory only for the length of one request. */
public record CardInput(String pan, int expMonth, int expYear, String cvv) {

    public String last4() {
        return pan.substring(pan.length() - 4);
    }

    /** Never print card details, not even by accident. */
    @Override
    public String toString() {
        return "CardInput[****]";
    }
}
