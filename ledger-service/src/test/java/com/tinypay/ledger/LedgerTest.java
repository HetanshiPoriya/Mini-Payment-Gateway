package com.tinypay.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.events.Event;
import com.tinypay.common.events.Topics;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"tinypay.internal-token=x", "management.tracing.enabled=false"})
class LedgerTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCopyToContainer(Transferable.of("CREATE USER ledger_app PASSWORD 'app'; "
                    + "CREATE SCHEMA ledger; GRANT USAGE ON SCHEMA ledger TO ledger_app;"),
                    "/docker-entrypoint-initdb.d/users.sql");

    @Container
    @ServiceConnection
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @DynamicPropertySource
    static void logins(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&currentSchema=ledger");
        registry.add("spring.datasource.password", () -> "app");
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
    }

    @Autowired LedgerService ledger;
    @Autowired JdbcClient jdbc;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired ObjectMapper json;

    @Test
    void unbalancedJournalsAreRejected() {
        assertThatThrownBy(() -> ledger.post(Journal.of("T", "1", "").debit("a", 100).credit("b", 99).build()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Journal.of("T", "2", "").debit("a", -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void paymentRefundAndSettlementMoveMoneyAsDocumented() {
        UUID m = UUID.randomUUID();
        String merchant = Accounts.merchant(m);
        long bankBefore = ledger.balance(Accounts.BANK);
        apply(event(Topics.PAYMENT_CAPTURED, m, "payment",
                Map.of("id", "pay_" + m, "amount", 100_000, "fee", 2000, "gst", 360)));
        assertThat(ledger.balance(merchant)).isEqualTo(97_640);

        apply(event(Topics.REFUND_CREATED, m, "refund", Map.of("id", "r1" + m, "amount", 20_000)));
        apply(event(Topics.REFUND_PROCESSED, m, "refund", Map.of("id", "r1" + m, "amount", 20_000)));
        apply(event(Topics.REFUND_CREATED, m, "refund", Map.of("id", "r2" + m, "amount", 5_000)));
        apply(event(Topics.REFUND_FAILED, m, "refund", Map.of("id", "r2" + m, "amount", 5_000)));
        assertThat(ledger.balance(merchant)).isEqualTo(77_640);

        Map<String, Object> settlement = Map.of("id", "s" + m, "gross", 100_000, "net", 77_640);
        apply(event(Topics.SETTLEMENT_CREATED, m, "settlement", settlement));
        apply(event(Topics.SETTLEMENT_PROCESSED, m, "settlement", settlement));
        assertThat(ledger.balance(merchant)).isZero();
        assertThat(ledger.balance(Accounts.BANK) - bankBefore).as("our fee and the tax stay in our account")
                .isEqualTo(2360);
        assertThat(ledger.checkInvariants()).isEmpty();
    }

    @Test
    void merchantBalanceMayGoNegative() {
        UUID m = UUID.randomUUID();
        apply(event(Topics.REFUND_CREATED, m, "refund", Map.of("id", "n" + m, "amount", 700)));
        assertThat(ledger.balance(Accounts.merchant(m))).isEqualTo(-700);
    }

    @Test
    void theApplicationLoginCannotRewriteHistory() {
        ledger.post(Journal.of("T", "locked", "").debit(Accounts.BANK, 5).credit(Accounts.GST_PAYABLE, 5).build());
        for (String sql : List.of("UPDATE journal_entries SET amount = 1", "DELETE FROM journal_entries",
                "DELETE FROM journal_transactions", "TRUNCATE journal_entries CASCADE")) {
            assertThatThrownBy(() -> jdbc.sql(sql).update()).as(sql).isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("permission denied");
        }
    }

    @Test
    void repeatedKafkaEventsPostOnceAndBadOnesAreParked() throws Exception {
        UUID m = UUID.randomUUID();
        String message = json.writeValueAsString(event(Topics.PAYMENT_CAPTURED, m, "payment",
                Map.of("id", "dup" + m, "amount", 1000, "fee", 20, "gst", 4)));
        kafka.send(Topics.PAYMENT_CAPTURED, "k", "not json");
        for (int i = 0; i < 5; i++) {
            kafka.send(Topics.PAYMENT_CAPTURED, "k", message).get();
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> ledger.balance(Accounts.merchant(m)) != 0);
        Thread.sleep(500);
        assertThat(ledger.balance(Accounts.merchant(m))).isEqualTo(976);
        assertThat(ledger.entriesFor("dup" + m)).hasSize(4);
    }

    @Test
    void invariantsHoldAfterTenThousandConcurrentRandomPostings() throws Exception {
        List<UUID> merchants = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> work = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                Random random = new Random(t);
                String prefix = "x" + t + "-";
                work.add(pool.submit(() -> {
                    for (int i = 0; i < 1250; i++) {
                        UUID m = merchants.get(random.nextInt(merchants.size()));
                        long amount = 100 + random.nextInt(1_000_000);
                        String id = prefix + i;
                        apply(switch (random.nextInt(3)) {
                            case 0 -> event(Topics.PAYMENT_CAPTURED, m, "payment", Map.of("id", id, "amount", amount,
                                    "fee", amount / 50, "gst", amount / 300));
                            case 1 -> event(Topics.REFUND_CREATED, m, "refund", Map.of("id", id, "amount", amount));
                            default -> event(Topics.SETTLEMENT_CREATED, m, "settlement",
                                    Map.of("id", id, "gross", amount, "net", amount / 2 - 1000));
                        });
                    }
                }));
            }
            for (Future<?> f : work) {
                f.get(); // a deadlock would surface here
            }
        }
        assertThat(ledger.checkInvariants()).isEmpty();
        assertThat(jdbc.sql("SELECT SUM(CASE direction WHEN 'D' THEN amount ELSE -amount END) FROM journal_entries")
                .query(Long.class).single()).isZero();
    }

    private void apply(Event event) {
        PostingRules.journalsFor(event).forEach(ledger::post);
    }

    private Event event(String type, UUID merchant, String name, Map<String, Object> body) {
        return new Event("evt_1", type, 0, merchant, json.valueToTree(Map.of(name, body)));
    }
}
