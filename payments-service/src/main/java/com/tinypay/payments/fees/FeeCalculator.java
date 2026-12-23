package com.tinypay.payments.fees;

/**
 * Fees in whole paise. Each percentage is rounded half up, and the net is always
 * {@code gross - fee - gst}, so the parts add up to the gross exactly.
 */
public final class FeeCalculator {

    private static final int BPS = 10_000;

    private FeeCalculator() {}

    public record Fees(long fee, long gst, long net) {}

    public static Fees calculate(long gross, int feeBps, long fixedFee, int gstBps) {
        long fee = percent(gross, feeBps) + fixedFee;
        long gst = percent(fee, gstBps);
        if (fee + gst > gross) {
            // A fixed fee on a tiny payment: charge at most the payment itself.
            fee = gross * BPS / (BPS + gstBps);
            gst = gross - fee;
        }
        return new Fees(fee, gst, gross - fee - gst);
    }

    private static long percent(long amount, int bps) {
        return (amount * bps + BPS / 2) / BPS;
    }
}
