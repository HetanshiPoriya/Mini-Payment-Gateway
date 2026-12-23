package com.tinypay.payments.bank;

public record BankReply(BankState state, String bankTxnId, String errorCode) {

    public static BankReply of(BankState state) {
        return new BankReply(state, null, null);
    }

    public String message() {
        return switch (errorCode == null ? "" : errorCode) {
            case "INSUFFICIENT_FUNDS" -> "The card does not have enough balance";
            case "EXPIRED_CARD" -> "The card has expired";
            case "DECLINED_BY_CUSTOMER" -> "The request was declined in the UPI app";
            case "EXPIRED" -> "The request was not approved in time";
            default -> "The bank declined the payment";
        };
    }
}
