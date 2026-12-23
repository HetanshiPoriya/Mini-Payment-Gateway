package com.tinypay.ledger;

import java.util.UUID;

/** The chart of accounts. */
public final class Accounts {

    /** Asset: captured money the bank still owes us. */
    public static final String RECEIVABLE = "customer_funds_receivable";
    /** Asset: money in TinyPay's own bank account. */
    public static final String BANK = "bank_settlement_account";
    /** Liability: refunds promised but not yet paid. */
    public static final String REFUNDS_PAYABLE = "refunds_payable";
    /** Liability: settlements sent but not yet confirmed. */
    public static final String PAYOUTS_IN_TRANSIT = "merchant_payouts_in_transit";
    /** Revenue: what TinyPay earns. */
    public static final String FEE_REVENUE = "fee_revenue";
    /** Liability: tax collected on fees. */
    public static final String GST_PAYABLE = "gst_payable";

    private Accounts() {}

    /** Liability: what we owe this merchant. Negative when refunds exceed collections. */
    public static String merchant(UUID merchantId) {
        return "merchant_balance:" + merchantId;
    }

    static String typeOf(String accountId) {
        return switch (accountId) {
            case RECEIVABLE, BANK -> "ASSET";
            case FEE_REVENUE -> "REVENUE";
            default -> "LIABILITY";
        };
    }
}
