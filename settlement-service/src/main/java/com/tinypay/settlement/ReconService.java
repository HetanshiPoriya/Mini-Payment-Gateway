package com.tinypay.settlement;

import com.tinypay.common.web.ApiException;
import com.tinypay.settlement.Clients.OurTxn;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;

/** Compares a day of our records with the bank's report, line by line. */
@Service
public class ReconService {

    private static final Logger log = LoggerFactory.getLogger(ReconService.class);

    public enum Category {
        MATCHED, MISSING_AT_BANK, MISSING_AT_TINYPAY, AMOUNT_MISMATCH, STATUS_MISMATCH, AUTO_RESOLVED, STILL_OPEN;

        boolean critical() {
            return this != MATCHED && this != AUTO_RESOLVED && this != STILL_OPEN;
        }
    }

    public record BankRow(String reference, String bankTxnId, String type, long amount, String status) {}

    public record Item(Category category, String type, String reference, Long ourAmount, Long bankAmount,
                       String ourStatus, String bankStatus, boolean resolved) {}

    public record Run(UUID id, LocalDate forDate, int matched, int missingAtBank, int missingAtTinypay,
                      int amountMismatch, int statusMismatch, int autoResolved, int stillOpen, long matchedAmount,
                      OffsetDateTime createdAt) {}

    public record Report(Run run, List<Item> exceptions) {}

    private final Clients clients;
    private final SettlementRepository settlements;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final MeterRegistry metrics;

    public ReconService(Clients clients, SettlementRepository settlements, JdbcClient jdbc,
            PlatformTransactionManager transactions, MeterRegistry metrics) {
        this.clients = clients;
        this.settlements = settlements;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.metrics = metrics;
    }

    @Scheduled(cron = "0 0 3 * * *", zone = "Asia/Kolkata")
    @SchedulerLock(name = "reconciliation", lockAtMostFor = "2h")
    public void nightly() {
        run(LocalDate.now(SettlementApplication.INDIA).minusDays(1));
    }

    public Report run(LocalDate date) {
        Map<String, OurTxn> ours = ours(date);
        Map<String, BankRow> bank = bankRows(date);
        // Around midnight the two sides can date the same transaction differently, so an entry that has no
        // partner is looked up on the neighbouring days before it counts as missing.
        Map<String, BankRow> bankNearby = new HashMap<>(bankRows(date.minusDays(1)));
        bankNearby.putAll(bankRows(date.plusDays(1)));
        Set<String> oursNearby = new HashSet<>(ours(date.minusDays(1)).keySet());
        oursNearby.addAll(ours(date.plusDays(1)).keySet());

        ZonedDateTime dayEnd = date.plusDays(1).atStartOfDay(SettlementApplication.INDIA);
        boolean dayIsOver = ZonedDateTime.now(SettlementApplication.INDIA).isAfter(dayEnd.plusMinutes(30));

        List<Item> items = new ArrayList<>();
        for (OurTxn o : ours.values()) {
            BankRow b = bank.remove(o.reference());
            items.add(compare(o, b != null ? b : bankNearby.get(o.reference()), dayIsOver));
        }
        for (BankRow b : bank.values()) {
            if (!oursNearby.contains(b.reference())) {
                items.add(new Item(Category.MISSING_AT_TINYPAY, b.type(), b.reference(), null, b.amount(), null,
                        b.status(), false));
            }
        }
        return save(date, items);
    }

    private Item compare(OurTxn o, BankRow b, boolean dayIsOver) {
        String expected = asBankStatus(o.status());
        boolean open = expected.equals("PENDING");
        if (b == null) {
            if (open && dayIsOver) {
                return resolve(o, null, "NOT_FOUND");
            }
            Category category = open ? Category.STILL_OPEN
                    : expected.equals("FAILED") ? Category.MATCHED : Category.MISSING_AT_BANK;
            return item(category, o, null, false);
        }
        if (b.amount() != o.amount()) {
            return item(Category.AMOUNT_MISMATCH, o, b, false);
        }
        if (expected.equals(b.status())) {
            return item(open ? Category.STILL_OPEN : Category.MATCHED, o, b, false);
        }
        // Something we had not finished, on which the bank has the final word.
        boolean bankIsFurther = open
                || expected.equals("AUTHORIZED") && (b.status().equals("CAPTURED") || b.status().equals("VOIDED"));
        return bankIsFurther ? resolve(o, b, b.status()) : item(Category.STATUS_MISMATCH, o, b, false);
    }

    private Item resolve(OurTxn o, BankRow b, String bankState) {
        try {
            if (o.type().equals("PAYOUT")) {
                if (b == null || !b.status().equals("PROCESSED")) {
                    return item(Category.STILL_OPEN, o, b, false); // the next settlement run sends it again
                }
                settlements.paid(o.reference(), b.bankTxnId());
            } else {
                clients.resolve(o.reference(), bankState, b == null ? null : b.bankTxnId());
            }
            return item(Category.AUTO_RESOLVED, o, b, true);
        } catch (RestClientException e) {
            log.warn("Could not resolve {}", o.reference(), e);
            return item(Category.STATUS_MISMATCH, o, b, false);
        }
    }

    private static Item item(Category category, OurTxn o, BankRow b, boolean resolved) {
        return new Item(category, o.type(), o.reference(), o.amount(), b == null ? null : b.amount(), o.status(),
                b == null ? null : b.status(), resolved);
    }

    /** Our statuses in the bank's words. */
    private static String asBankStatus(String ours) {
        return switch (ours) {
            case "CREATED", "PENDING", "PROCESSING" -> "PENDING";
            case "PARTIALLY_REFUNDED", "REFUNDED" -> "CAPTURED";
            default -> ours;
        };
    }

    private Map<String, OurTxn> ours(LocalDate date) {
        Map<String, OurTxn> all = new LinkedHashMap<>();
        clients.transactions(date).forEach(t -> all.put(t.reference(), t));
        settlements.payoutsCreatedOn(date).forEach(s -> all.put(s.bankReference(),
                new OurTxn(s.bankReference(), "PAYOUT", s.id(), s.merchantId(), s.net(), s.status())));
        return all;
    }

    private Map<String, BankRow> bankRows(LocalDate date) {
        return parse(clients.bankReport(date));
    }

    static Map<String, BankRow> parse(String csv) {
        Map<String, BankRow> rows = new LinkedHashMap<>();
        csv.lines().skip(1).filter(line -> !line.isBlank()).forEach(line -> {
            String[] c = line.split(",");
            if (c.length != 5) {
                throw new IllegalStateException("Unexpected line in the bank report: " + line);
            }
            rows.put(c[0], new BankRow(c[0], c[1], c[2], Long.parseLong(c[3]), c[4]));
        });
        return rows;
    }

    private Report save(LocalDate date, List<Item> items) {
        Map<Category, Integer> counts = new HashMap<>();
        items.forEach(i -> counts.merge(i.category(), 1, Integer::sum));
        long matchedAmount = items.stream()
                .filter(i -> i.category() == Category.MATCHED && i.bankAmount() != null
                        && !"FAILED".equals(i.bankStatus()))
                .mapToLong(Item::ourAmount).sum();
        UUID id = UUID.randomUUID();
        List<Item> exceptions = items.stream().filter(i -> i.category() != Category.MATCHED).toList();
        tx.executeWithoutResult(status -> {
            jdbc.sql("""
                    INSERT INTO recon_runs (id, for_date, matched, missing_at_bank, missing_at_tinypay,
                      amount_mismatch, status_mismatch, auto_resolved, still_open, matched_amount)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(id, date, counts.getOrDefault(Category.MATCHED, 0),
                            counts.getOrDefault(Category.MISSING_AT_BANK, 0),
                            counts.getOrDefault(Category.MISSING_AT_TINYPAY, 0),
                            counts.getOrDefault(Category.AMOUNT_MISMATCH, 0),
                            counts.getOrDefault(Category.STATUS_MISMATCH, 0),
                            counts.getOrDefault(Category.AUTO_RESOLVED, 0),
                            counts.getOrDefault(Category.STILL_OPEN, 0), matchedAmount)
                    .update();
            for (Item i : exceptions) {
                jdbc.sql("""
                        INSERT INTO recon_items (run_id, category, type, reference, our_amount, bank_amount,
                                                 our_status, bank_status, resolved)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                        .params(id, i.category().name(), i.type(), i.reference(), i.ourAmount(), i.bankAmount(),
                                i.ourStatus(), i.bankStatus(), i.resolved())
                        .update();
            }
        });
        for (Category category : Category.values()) {
            int n = counts.getOrDefault(category, 0);
            if (category.critical() && n > 0) {
                metrics.counter("recon_exceptions_total", "category", category.name()).increment(n);
                log.error("RECONCILIATION {}: {} transactions on {} need attention", category, n, date);
            }
        }
        return latest(date);
    }

    public List<Run> runs() {
        return jdbc.sql("SELECT * FROM recon_runs ORDER BY created_at DESC LIMIT 60").query(Run.class).list();
    }

    public Report latest(LocalDate date) {
        Run run = jdbc.sql("SELECT * FROM recon_runs WHERE for_date = ? ORDER BY created_at DESC LIMIT 1").param(date)
                .query(Run.class).optional().orElseThrow(() -> ApiException.notFound("recon_run"));
        return new Report(run, jdbc.sql("SELECT category, type, reference, our_amount, bank_amount, our_status, "
                + "bank_status, resolved FROM recon_items WHERE run_id = ? ORDER BY category, reference")
                .param(run.id()).query(Item.class).list());
    }
}
