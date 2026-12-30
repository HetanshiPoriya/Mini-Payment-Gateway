package com.tinypay.payments.card;

import com.tinypay.common.Luhn;
import com.tinypay.common.web.ApiException;
import java.time.Clock;
import java.time.YearMonth;
import java.util.Set;

/** Checks done before the bank is contacted. Only well-known test number ranges are accepted. */
public final class CardValidator {

    private static final Set<String> TEST_BINS = Set.of("411111", "400000", "555555");

    private CardValidator() {}

    public static CardInput validate(String number, int expMonth, int expYear, String cvv, Clock clock) {
        String pan = number == null ? "" : number.replaceAll("[ -]", "");
        if (!pan.matches("\\d{13,19}") || !Luhn.valid(pan)) {
            throw ApiException.badRequest("invalid_card_number", "The card number is not valid", "number");
        }
        if (!TEST_BINS.contains(pan.substring(0, 6))) {
            throw ApiException.badRequest("test_cards_only", "TinyPay accepts test cards only", "number");
        }
        int year = expYear < 100 ? 2000 + expYear : expYear;
        if (expMonth < 1 || expMonth > 12 || year < 2000 || year > 2100
                || YearMonth.of(year, expMonth).isBefore(YearMonth.now(clock))) {
            throw ApiException.badRequest("invalid_expiry", "The expiry date is in the past or not valid", "exp_month");
        }
        if (cvv == null || !cvv.matches("\\d{3,4}")) {
            throw ApiException.badRequest("invalid_cvv", "The CVV must be 3 or 4 digits", "cvv");
        }
        return new CardInput(pan, expMonth, year, cvv);
    }

    /** Works out the card network from the first digits (the BIN). */
    public static String network(String pan) {
        int two = Integer.parseInt(pan.substring(0, 2));
        int four = Integer.parseInt(pan.substring(0, 4));
        if (pan.startsWith("4")) {
            return "VISA";
        }
        if ((two >= 51 && two <= 55) || (four >= 2221 && four <= 2720)) {
            return "MASTERCARD";
        }
        if (two == 60 || two == 65 || two == 81 || two == 82 || pan.startsWith("508")) {
            return "RUPAY";
        }
        if (two == 34 || two == 37) {
            return "AMEX";
        }
        return "UNKNOWN";
    }
}
