package com.tinypay.ledger;

import static com.tinypay.ledger.Accounts.BANK;
import static com.tinypay.ledger.Accounts.FEE_REVENUE;
import static com.tinypay.ledger.Accounts.GST_PAYABLE;
import static com.tinypay.ledger.Accounts.PAYOUTS_IN_TRANSIT;
import static com.tinypay.ledger.Accounts.RECEIVABLE;
import static com.tinypay.ledger.Accounts.REFUNDS_PAYABLE;

import com.fasterxml.jackson.databind.JsonNode;
import com.tinypay.common.events.Event;
import com.tinypay.common.events.Topics;
import java.util.List;

/** Which entries each business event produces. */
public final class PostingRules {

    private PostingRules() {}

    public static List<Journal> journalsFor(Event event) {
        String merchant = Accounts.merchant(event.merchantId());
        return switch (event.type()) {
            case Topics.PAYMENT_CAPTURED -> {
                JsonNode p = required(event, "payment");
                long gross = amount(p, "amount");
                long fee = amount(p, "fee");
                long gst = amount(p, "gst");
                yield List.of(Journal.of("PAYMENT_CAPTURE", id(p), "Payment captured")
                        .debit(RECEIVABLE, gross).credit(merchant, gross - fee - gst)
                        .credit(FEE_REVENUE, fee).credit(GST_PAYABLE, gst).build());
            }
            // The merchant stops being owed the money as soon as a refund is accepted. Fees are kept.
            case Topics.REFUND_CREATED -> {
                JsonNode r = required(event, "refund");
                yield List.of(Journal.of("REFUND", id(r), "Refund accepted")
                        .debit(merchant, amount(r, "amount")).credit(REFUNDS_PAYABLE, amount(r, "amount")).build());
            }
            case Topics.REFUND_PROCESSED -> {
                JsonNode r = required(event, "refund");
                yield List.of(Journal.of("REFUND_PAID", id(r), "Refund paid to customer")
                        .debit(REFUNDS_PAYABLE, amount(r, "amount")).credit(BANK, amount(r, "amount")).build());
            }
            // Entries are never edited: a failed refund is undone by posting the opposite.
            case Topics.REFUND_FAILED -> {
                JsonNode r = required(event, "refund");
                yield List.of(Journal.of("REFUND_REVERSED", id(r), "Refund failed, reversed")
                        .debit(REFUNDS_PAYABLE, amount(r, "amount")).credit(merchant, amount(r, "amount")).build());
            }
            case Topics.SETTLEMENT_CREATED -> {
                JsonNode s = required(event, "settlement");
                long gross = amount(s, "gross");
                long net = s.path("net").asLong(); // negative when the merchant owes us: nothing is paid out
                var journals = new java.util.ArrayList<Journal>();
                if (gross > 0) {
                    journals.add(Journal.of("ACQUIRER_FUNDING", id(s), "Bank paid us the captured amounts")
                            .debit(BANK, gross).credit(RECEIVABLE, gross).build());
                }
                if (net > 0) {
                    journals.add(Journal.of("SETTLEMENT", id(s), "Settlement sent to merchant")
                            .debit(merchant, net).credit(PAYOUTS_IN_TRANSIT, net).build());
                }
                yield journals;
            }
            case Topics.SETTLEMENT_PROCESSED -> {
                JsonNode s = required(event, "settlement");
                yield List.of(Journal.of("SETTLEMENT_PAID", id(s), "Settlement confirmed by bank")
                        .debit(PAYOUTS_IN_TRANSIT, amount(s, "net")).credit(BANK, amount(s, "net")).build());
            }
            default -> List.of();
        };
    }

    private static JsonNode required(Event event, String name) {
        JsonNode node = event.data().get(name);
        if (node == null) {
            throw new IllegalArgumentException("Event " + event.id() + " has no " + name);
        }
        return node;
    }

    private static String id(JsonNode node) {
        return node.get("id").asText();
    }

    private static long amount(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || value.asLong() < 0) {
            throw new IllegalArgumentException("Bad or missing " + field + " in " + node);
        }
        return value.asLong();
    }
}
