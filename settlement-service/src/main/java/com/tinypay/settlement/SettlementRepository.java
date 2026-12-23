package com.tinypay.settlement;

import com.tinypay.common.events.Outbox;
import com.tinypay.common.events.Topics;
import com.tinypay.settlement.Settlement.Draft;
import com.tinypay.settlement.Settlement.Item;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class SettlementRepository {

    private final JdbcClient jdbc;
    private final Outbox outbox;

    public SettlementRepository(JdbcClient jdbc, Outbox outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /**
     * Merchants with something unsettled up to this date. Items from earlier days are included, so an
     * event that arrived after its own day was settled is picked up by the next run.
     */
    public List<UUID> merchantsToSettle(LocalDate date) {
        return jdbc.sql("""
                SELECT DISTINCT i.merchant_id FROM settleable_items i
                WHERE NOT i.settled AND i.day <= :d
                  AND NOT EXISTS (SELECT 1 FROM settlements s WHERE s.merchant_id = i.merchant_id AND s.for_date = :d)
                ORDER BY i.merchant_id""").param("d", date).query(UUID.class).list();
    }

    public Draft draft(UUID merchantId, LocalDate date) {
        List<Item> items = jdbc.sql("SELECT item_type, item_id, amount, fee, gst FROM settleable_items "
                + "WHERE merchant_id = ? AND NOT settled AND day <= ? ORDER BY item_type, item_id")
                .params(merchantId, date).query(Item.class).list();
        long previousNet = jdbc.sql("SELECT net FROM settlements WHERE merchant_id = ? ORDER BY created_at DESC LIMIT 1")
                .param(merchantId).query(Long.class).optional().orElse(0L);
        return Settlement.calculate(merchantId, date, items, Math.max(0, -previousNet));
    }

    /** Saves the settlement, marks its items and queues the ledger event, all in one transaction. */
    @Transactional
    public void save(Draft draft) {
        Settlement s = draft.settlement();
        jdbc.sql("""
                INSERT INTO settlements (id, merchant_id, for_date, gross, refunds, fees, gst, carry_forward, net,
                                         status, bank_reference)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(s.id(), s.merchantId(), s.forDate(), s.gross(), s.refunds(), s.fees(), s.gst(),
                        s.carryForward(), s.net(), s.status(), s.bankReference())
                .update();
        for (Item i : draft.items()) {
            jdbc.sql("INSERT INTO settlement_items (settlement_id, item_type, item_id, amount, fee, gst) "
                    + "VALUES (?, ?, ?, ?, ?, ?)")
                    .params(s.id(), i.itemType(), i.itemId(), i.amount(), i.fee(), i.gst()).update();
            jdbc.sql("UPDATE settleable_items SET settled = true WHERE item_type = ? AND item_id = ?")
                    .params(i.itemType(), i.itemId()).update();
        }
        publish(Topics.SETTLEMENT_CREATED, s);
    }

    public List<Settlement> unpaid() {
        return jdbc.sql("SELECT * FROM settlements WHERE status IN ('CREATED', 'PROCESSING', 'FAILED') "
                + "ORDER BY created_at").query(Settlement.class).list();
    }

    public void mark(String id, String status, String failureReason) {
        jdbc.sql("UPDATE settlements SET status = ?, failure_reason = ? WHERE id = ? AND status <> 'PROCESSED'")
                .params(status, failureReason, id).update();
    }

    @Transactional
    public void paid(String bankReference, String utr) {
        int updated = jdbc.sql("UPDATE settlements SET status = 'PROCESSED', utr = ?, failure_reason = NULL "
                + "WHERE bank_reference = ? AND status <> 'PROCESSED'").params(utr, bankReference).update();
        if (updated == 1) {
            publish(Topics.SETTLEMENT_PROCESSED, jdbc.sql("SELECT * FROM settlements WHERE bank_reference = ?")
                    .param(bankReference).query(Settlement.class).single());
        }
    }

    public List<Settlement> list(UUID merchantId, LocalDate from, LocalDate to) {
        return jdbc.sql("""
                SELECT * FROM settlements WHERE merchant_id = :m
                  AND for_date >= COALESCE(CAST(:from AS date), for_date)
                  AND for_date <= COALESCE(CAST(:to AS date), for_date)
                ORDER BY for_date DESC LIMIT 100""")
                .param("m", merchantId).param("from", from).param("to", to).query(Settlement.class).list();
    }

    public Settlement find(UUID merchantId, String id) {
        return jdbc.sql("SELECT * FROM settlements WHERE id = ? AND merchant_id = ?").params(id, merchantId)
                .query(Settlement.class).optional().orElse(null);
    }

    public List<Item> items(String settlementId) {
        return jdbc.sql("SELECT item_type, item_id, amount, fee, gst FROM settlement_items WHERE settlement_id = ? "
                + "ORDER BY item_type, item_id").param(settlementId).query(Item.class).list();
    }

    /** Payouts sent on a given day, for reconciliation. */
    public List<Settlement> payoutsCreatedOn(LocalDate date) {
        return jdbc.sql("""
                SELECT * FROM settlements WHERE net > 0
                  AND created_at >= (CAST(:d AS date))::timestamp AT TIME ZONE 'Asia/Kolkata'
                  AND created_at < (CAST(:d AS date) + 1)::timestamp AT TIME ZONE 'Asia/Kolkata'""")
                .param("d", date).query(Settlement.class).list();
    }

    private void publish(String topic, Settlement s) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", s.id());
        view.put("for_date", s.forDate().toString());
        view.put("gross", s.gross());
        view.put("refunds", s.refunds());
        view.put("fees", s.fees());
        view.put("gst", s.gst());
        view.put("carry_forward", s.carryForward());
        view.put("net", s.net());
        view.put("status", s.status());
        view.put("utr", s.utr());
        outbox.save(topic, s.merchantId().toString(), s.merchantId(), Map.of("settlement", view));
    }
}
