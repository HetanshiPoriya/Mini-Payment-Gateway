package com.tinypay.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.events.Event;
import com.tinypay.settlement.Clients.OurTxn;
import com.tinypay.settlement.Clients.Payout;
import com.tinypay.settlement.Clients.PayoutAccount;
import com.tinypay.settlement.ReconService.Category;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.ResourceAccessException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The outbox publisher is paused, so the tests can read the events that would be sent. */
@Testcontainers
@SpringBootTest(properties = {"tinypay.internal-token=x", "settlement.bank-api-key=x",
        "tinypay.outbox.poll-ms=3600000", "management.tracing.enabled=false",
        "spring.kafka.listener.auto-startup=false", "spring.kafka.admin.auto-create=false"})
class SettlementTest {

    static final LocalDate DAY1 = LocalDate.of(2026, 1, 10);
    static final LocalDate DAY2 = DAY1.plusDays(1);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @MockitoBean Clients clients;
    @MockitoBean KafkaTemplate<String, String> kafka;
    @Autowired ItemListener items;
    @Autowired SettlementJob.Runner job;
    @Autowired SettlementRepository settlements;
    @Autowired ReconService recon;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;

    UUID merchant;

    @BeforeEach
    void clean() {
        jdbc.sql("TRUNCATE settlement_items, settlements, settleable_items, outbox, recon_items, recon_runs").update();
        merchant = UUID.randomUUID();
        when(clients.payoutAccount(any())).thenReturn(new PayoutAccount("APPROVED", "123456789", "MOCK0000001"));
        when(clients.payout(anyString(), any(), anyLong())).thenReturn(new Payout("UTR1", "PROCESSED"));
        when(clients.transactions(any())).thenReturn(List.of());
        when(clients.bankReport(any())).thenReturn("our_reference,bank_reference,type,amount,status\n");
    }

    @Test
    void settlesNetOfFeesAndRefundsOnceHoweverOftenItRuns() throws Exception {
        payment("p1", 100_000, DAY1);
        payment("p1", 100_000, DAY1); // the same event again
        payment("p2", 50_000, DAY1);
        refund("r1", 20_000, DAY1);
        payment("p3", 70_000, DAY2); // not part of this day

        assertThat(job.run(DAY1)).isEqualTo("COMPLETED");
        assertThat(job.run(DAY1)).isEqualTo("COMPLETED");

        Settlement s = only();
        assertThat(List.of(s.gross(), s.refunds(), s.fees(), s.gst(), s.net()))
                .containsExactly(150_000L, 20_000L, 3_000L, 540L, 126_460L);
        assertThat(s.status()).isEqualTo("PROCESSED");
        assertThat(s.utr()).isEqualTo("UTR1");
        assertThat(settlements.items(s.id())).hasSize(3);
        verify(clients, times(1)).payout(anyString(), any(), eq(126_460L));
        assertThat(jdbc.sql("SELECT topic FROM outbox ORDER BY id").query(String.class).list())
                .containsExactly("settlement.created", "settlement.processed");
    }

    @Test
    void negativeBalanceIsCarriedForward() throws Exception {
        payment("p1", 10_000, DAY1);
        refund("r1", 50_000, DAY1);
        job.run(DAY1);
        assertThat(only().status()).isEqualTo("CARRIED");
        assertThat(only().net()).isEqualTo(10_000 - 50_000 - 200 - 36);
        verify(clients, never()).payout(anyString(), any(), anyLong());

        payment("p2", 100_000, DAY2);
        job.run(DAY2);
        Settlement second = settlements.list(merchant, DAY2, DAY2).getFirst();
        assertThat(second.carryForward()).isEqualTo(40_236);
        assertThat(second.net()).isEqualTo(97_640 - 40_236);
        assertThat(second.status()).isEqualTo("PROCESSED");
    }

    @Test
    void unconfirmedPayoutIsRetriedWithTheSameReference() throws Exception {
        payment("p1", 100_000, DAY1);
        when(clients.payout(anyString(), any(), anyLong())).thenThrow(new ResourceAccessException("timeout"));
        job.run(DAY1);
        String reference = only().bankReference();
        assertThat(only().status()).isEqualTo("PROCESSING");

        org.mockito.Mockito.doReturn(new Payout("UTR2", "PROCESSED")).when(clients)
                .payout(anyString(), any(), anyLong());
        job.run(DAY1);
        assertThat(only().status()).isEqualTo("PROCESSED");
        verify(clients, times(2)).payout(eq(reference), any(), eq(97_640L));
    }

    @Test
    void merchantWithoutApprovedKycIsNotPaidYet() throws Exception {
        payment("p1", 100_000, DAY1);
        when(clients.payoutAccount(any())).thenReturn(new PayoutAccount("PENDING", "123456789", "MOCK0000001"));
        job.run(DAY1);
        assertThat(only().status()).isEqualTo("FAILED");
        assertThat(only().failureReason()).contains("KYC");
    }

    @Test
    void settlesManyMerchantsAcrossChunks() throws Exception {
        for (int i = 0; i < 120; i++) {
            merchant = UUID.randomUUID();
            payment("m" + i, 10_000, DAY1);
        }
        job.run(DAY1);
        assertThat(jdbc.sql("SELECT count(*) FROM settlements WHERE status = 'PROCESSED'").query(Long.class).single())
                .isEqualTo(120);
    }

    @Test
    void reconciliationFindsEveryKindOfMismatch() {
        when(clients.transactions(DAY1)).thenReturn(List.of(
                ours("OK", 100, "REFUNDED"), ours("FAILED_NEVER_SENT", 100, "FAILED"),
                ours("GONE", 100, "CAPTURED"), ours("AMOUNT", 100, "CAPTURED"),
                ours("CHARGED", 100, "FAILED"), ours("PEND_OK", 100, "PENDING"),
                ours("PEND_GONE", 100, "PENDING"), ours("MIDNIGHT", 100, "CAPTURED")));
        when(clients.bankReport(DAY1)).thenReturn("""
                our_reference,bank_reference,type,amount,status
                OK,B1,CARD,100,CAPTURED
                AMOUNT,B2,CARD,90,CAPTURED
                CHARGED,B3,CARD,100,CAPTURED
                PEND_OK,B4,CARD,100,CAPTURED
                STRANGER,B5,CARD,100,CAPTURED
                """);
        when(clients.bankReport(DAY2)).thenReturn("""
                our_reference,bank_reference,type,amount,status
                MIDNIGHT,B6,CARD,100,CAPTURED
                """);

        var report = recon.run(DAY1);

        Map<String, Category> found = new java.util.HashMap<>();
        report.exceptions().forEach(i -> found.put(i.reference(), i.category()));
        assertThat(found).isEqualTo(Map.of(
                "GONE", Category.MISSING_AT_BANK, "AMOUNT", Category.AMOUNT_MISMATCH,
                "CHARGED", Category.STATUS_MISMATCH, "PEND_OK", Category.AUTO_RESOLVED,
                "PEND_GONE", Category.AUTO_RESOLVED, "STRANGER", Category.MISSING_AT_TINYPAY));
        assertThat(report.run().matched()).isEqualTo(3);
        assertThat(report.run().matchedAmount()).isEqualTo(200);
        verify(clients).resolve("PEND_OK", "CAPTURED", "B4");
        verify(clients).resolve("PEND_GONE", "NOT_FOUND", null);
    }

    @Test
    void openPaymentsAreLeftAloneWhileTheDayIsStillRunning() {
        LocalDate today = LocalDate.now(SettlementApplication.INDIA);
        when(clients.transactions(today)).thenReturn(List.of(ours("NOW", 100, "PENDING")));
        assertThat(recon.run(today).exceptions().getFirst().category()).isEqualTo(Category.STILL_OPEN);
        verify(clients, never()).resolve(anyString(), anyString(), any());
    }

    private Settlement only() {
        List<Settlement> all = settlements.list(merchant, null, null);
        assertThat(all).hasSize(1);
        return all.getFirst();
    }

    private static OurTxn ours(String reference, long amount, String status) {
        return new OurTxn(reference, "PAYMENT", "pay_" + reference, UUID.randomUUID(), amount, status);
    }

    private void payment(String id, long amount, LocalDate day) throws Exception {
        long fee = amount / 50;
        send("payment.captured", "payment", Map.of("id", id, "amount", amount, "fee", fee, "gst", fee * 18 / 100,
                "captured_at", noon(day)));
    }

    private void refund(String id, long amount, LocalDate day) throws Exception {
        send("refund.processed", "refund", Map.of("id", id, "amount", amount, "processed_at", noon(day)));
    }

    private void send(String type, String name, Map<String, Object> body) throws Exception {
        items.on(json.writeValueAsString(new Event("e", type, 0, merchant, json.valueToTree(Map.of(name, body)))));
    }

    private static long noon(LocalDate day) {
        return day.atTime(12, 0).atZone(SettlementApplication.INDIA).toEpochSecond();
    }
}
