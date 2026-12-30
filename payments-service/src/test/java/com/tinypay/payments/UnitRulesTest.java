package com.tinypay.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tinypay.common.web.ApiException;
import com.tinypay.payments.card.CardValidator;
import com.tinypay.payments.fees.FeeCalculator;
import com.tinypay.payments.payment.PaymentStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class UnitRulesTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void onlyTheDocumentedPaymentTransitionsAreAllowed() {
        Map<PaymentStatus, Set<PaymentStatus>> allowed = Map.of(
                PaymentStatus.CREATED, EnumSet.of(PaymentStatus.PENDING, PaymentStatus.AUTHORIZED,
                        PaymentStatus.CAPTURED, PaymentStatus.FAILED),
                PaymentStatus.PENDING, EnumSet.of(PaymentStatus.AUTHORIZED, PaymentStatus.CAPTURED,
                        PaymentStatus.FAILED),
                PaymentStatus.AUTHORIZED, EnumSet.of(PaymentStatus.CAPTURED, PaymentStatus.VOIDED),
                PaymentStatus.CAPTURED, EnumSet.of(PaymentStatus.PARTIALLY_REFUNDED, PaymentStatus.REFUNDED),
                PaymentStatus.PARTIALLY_REFUNDED, EnumSet.of(PaymentStatus.PARTIALLY_REFUNDED,
                        PaymentStatus.REFUNDED));
        for (PaymentStatus from : PaymentStatus.values()) {
            for (PaymentStatus to : PaymentStatus.values()) {
                assertThat(from.canMoveTo(to)).as(from + " -> " + to)
                        .isEqualTo(allowed.getOrDefault(from, Set.of()).contains(to));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"100000,200,0,1800,2000,360,97640", "49900,200,0,1800,998,180,48722", "125,200,0,1800,3,1,121",
            "100,100,0,1800,1,0,99", "100000,0,0,1800,0,0,100000", "100,200,200,1800,84,16,0"})
    void feesInPaise(long gross, int bps, long fixed, int gstBps, long fee, long gst, long net) {
        assertThat(FeeCalculator.calculate(gross, bps, fixed, gstBps)).isEqualTo(new FeeCalculator.Fees(fee, gst, net));
    }

    @Test
    void feePartsAlwaysAddUpToTheGross() {
        Random random = new Random(7);
        for (int i = 0; i < 100_000; i++) {
            long gross = 100 + random.nextLong(50_000_000);
            var f = FeeCalculator.calculate(gross, random.nextInt(501), random.nextInt(1000), 1800);
            assertThat(f.fee() + f.gst() + f.net()).isEqualTo(gross);
            assertThat(Math.min(f.net(), Math.min(f.fee(), f.gst()))).isNotNegative();
        }
    }

    @ParameterizedTest
    @CsvSource({"4111111111111111,VISA", "5555555555554444,MASTERCARD", "2221000000000009,MASTERCARD",
            "6521111111111117,RUPAY", "378282246310005,AMEX", "9111111111111111,UNKNOWN"})
    void networkComesFromTheFirstDigits(String pan, String network) {
        assertThat(CardValidator.network(pan)).isEqualTo(network);
    }

    @Test
    void cardChecks() {
        var card = CardValidator.validate("4111 1111 1111 1111", 12, 26, "123", CLOCK);
        assertThat(card.expYear()).isEqualTo(2026);
        assertThat(card.last4()).isEqualTo("1111");
        assertThat(card.toString()).doesNotContain("4111", "123");
        rejects("4111111111111112", 12, 30, "123", "invalid_card_number");
        rejects("4242424242424242", 12, 30, "123", "test_cards_only");
        rejects("4111111111111111", 11, 26, "123", "invalid_expiry");
        rejects("4111111111111111", 13, 30, "123", "invalid_expiry");
        rejects("4111111111111111", 12, Integer.MIN_VALUE, "123", "invalid_expiry");
        rejects("4111111111111111", 12, 30, "12", "invalid_cvv");
    }

    private static void rejects(String pan, int month, int year, String cvv, String reason) {
        assertThatThrownBy(() -> CardValidator.validate(pan, month, year, cvv, CLOCK))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }
}
