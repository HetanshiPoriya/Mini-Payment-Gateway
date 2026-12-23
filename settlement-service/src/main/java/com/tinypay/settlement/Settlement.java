package com.tinypay.settlement;

import com.tinypay.common.Ids;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record Settlement(String id, UUID merchantId, LocalDate forDate, long gross, long refunds, long fees, long gst,
                         long carryForward, long net, String status, String bankReference, String utr,
                         String failureReason, OffsetDateTime createdAt) {

    public record Item(String itemType, String itemId, long amount, long fee, long gst) {}

    public record Draft(Settlement settlement, List<Item> items) {}

    /** @param carry what the merchant still owed us after the previous settlement, as a positive number */
    static Draft calculate(UUID merchantId, LocalDate date, List<Item> items, long carry) {
        long gross = 0;
        long refunds = 0;
        long fees = 0;
        long gst = 0;
        for (Item i : items) {
            if (i.itemType().equals("PAYMENT")) {
                gross += i.amount();
                fees += i.fee();
                gst += i.gst();
            } else {
                refunds += i.amount();
            }
        }
        long net = gross - refunds - fees - gst - carry;
        String reference = "ST" + date.toString().replace("-", "").substring(2) + Ids.upper(12);
        return new Draft(new Settlement(Ids.of("setl"), merchantId, date, gross, refunds, fees, gst, carry, net,
                net > 0 ? "CREATED" : "CARRIED", reference, null, null, null), items);
    }
}
