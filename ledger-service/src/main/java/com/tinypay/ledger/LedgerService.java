package com.tinypay.ledger;

import com.tinypay.ledger.Journal.Line;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LedgerService {

    private static final Logger log = LoggerFactory.getLogger(LedgerService.class);

    private final JdbcClient jdbc;
    private final Counter violations;

    public LedgerService(JdbcClient jdbc, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.violations = metrics.counter("ledger_invariant_violations_total");
    }

    public record Violation(String rule, String subject, long expected, long actual) {}

    public record EntryView(String sourceType, String sourceId, String description, String direction,
                            String accountId, long amount) {}

    /**
     * Posts a journal: all lines or none.
     *
     * @return false when this source event was already posted
     */
    @Transactional
    public boolean post(Journal journal) {
        long debits = journal.total('D');
        long credits = journal.total('C');
        if (debits != credits || journal.lines().isEmpty()) {
            throw new IllegalArgumentException("Journal %s %s does not balance: debits %d, credits %d"
                    .formatted(journal.sourceType(), journal.sourceId(), debits, credits));
        }

        UUID id = UUID.randomUUID();
        int inserted = jdbc.sql("INSERT INTO journal_transactions (id, source_type, source_id, description) "
                + "VALUES (?, ?, ?, ?) ON CONFLICT (source_type, source_id) DO NOTHING")
                .params(id, journal.sourceType(), journal.sourceId(), journal.description()).update();
        if (inserted == 0) {
            return false;
        }

        // Sorted, so every transaction locks accounts in the same order and none can deadlock.
        Map<String, Long> changes = new TreeMap<>();
        for (Line line : journal.lines()) {
            boolean debitNormal = "ASSET".equals(Accounts.typeOf(line.accountId()));
            boolean increases = (line.direction() == 'D') == debitNormal;
            changes.merge(line.accountId(), increases ? line.amount() : -line.amount(), Math::addExact);
        }
        changes.forEach((account, change) -> jdbc.sql("""
                INSERT INTO ledger_accounts AS a (id, type, balance) VALUES (?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET balance = a.balance + excluded.balance""")
                .params(account, Accounts.typeOf(account), change).update());
        for (Line line : journal.lines()) {
            jdbc.sql("INSERT INTO journal_entries (transaction_id, account_id, direction, amount) VALUES (?, ?, ?, ?)")
                    .params(id, line.accountId(), String.valueOf(line.direction()), line.amount()).update();
        }
        return true;
    }

    public long balance(String accountId) {
        return jdbc.sql("SELECT balance FROM ledger_accounts WHERE id = ?").param(accountId).query(Long.class)
                .optional().orElse(0L);
    }

    public List<EntryView> entriesFor(String sourceId) {
        return jdbc.sql("""
                SELECT t.source_type, t.source_id, t.description, e.direction, e.account_id, e.amount
                FROM journal_transactions t JOIN journal_entries e ON e.transaction_id = t.id
                WHERE t.source_id = ? ORDER BY t.created_at, e.id""").param(sourceId).query(EntryView.class).list();
    }

    /**
     * Every journal balances, and every cached balance equals the one rebuilt from its entries. Each
     * check is a single statement, so it sees one consistent snapshot even while postings continue.
     */
    public List<Violation> checkInvariants() {
        List<Violation> found = new java.util.ArrayList<>(jdbc.sql("""
                SELECT 'journal_balances' AS rule, transaction_id::text AS subject,
                       SUM(amount) FILTER (WHERE direction = 'D') AS expected,
                       COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0) AS actual
                FROM journal_entries GROUP BY transaction_id
                HAVING COALESCE(SUM(amount) FILTER (WHERE direction = 'D'), 0)
                    <> COALESCE(SUM(amount) FILTER (WHERE direction = 'C'), 0)""").query(Violation.class).list());
        found.addAll(jdbc.sql("""
                SELECT 'cached_balance' AS rule, a.id AS subject, COALESCE(e.total, 0) AS expected, a.balance AS actual
                FROM ledger_accounts a
                LEFT JOIN (SELECT x.account_id,
                                  SUM(CASE WHEN (x.direction = 'D') = (y.type IN ('ASSET', 'EXPENSE'))
                                           THEN x.amount ELSE -x.amount END) AS total
                           FROM journal_entries x JOIN ledger_accounts y ON y.id = x.account_id
                           GROUP BY x.account_id) e ON e.account_id = a.id
                WHERE a.balance <> COALESCE(e.total, 0)""").query(Violation.class).list());
        return found;
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 60_000)
    @SchedulerLock(name = "ledgerInvariants")
    public void alertOnViolations() {
        List<Violation> found = checkInvariants();
        if (!found.isEmpty()) {
            violations.increment(found.size());
            log.error("LEDGER INVARIANT VIOLATED: {}", found);
        }
    }
}
