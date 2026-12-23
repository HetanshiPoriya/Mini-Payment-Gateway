package com.tinypay.settlement;

import com.tinypay.common.web.InternalClients;
import com.tinypay.settlement.SettlementApplication.SettlementProperties;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** The three systems this service talks to. */
@Component
public class Clients {

    private final RestClient merchants;
    private final RestClient payments;
    private final RestClient bank;

    public Clients(InternalClients clients, SettlementProperties p) {
        this.merchants = clients.create(p.merchantServiceUrl());
        this.payments = clients.create(p.paymentsServiceUrl());
        this.bank = clients.create(p.bankUrl(), p.bankApiKey(), p.bankTimeout());
    }

    public record PayoutAccount(String kycStatus, String account, String ifsc) {}

    public record OurTxn(String reference, String type, String id, UUID merchantId, long amount, String status) {}

    public record Payout(String bankTxnId, String status) {}

    public PayoutAccount payoutAccount(UUID merchantId) {
        return merchants.get().uri("/internal/merchants/{id}/payout-account", merchantId).retrieve()
                .body(PayoutAccount.class);
    }

    public List<OurTxn> transactions(LocalDate date) {
        return payments.get().uri("/internal/transactions?date={d}", date).retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public void resolve(String reference, String bankState, String bankTxnId) {
        Map<String, String> body = bankTxnId == null ? Map.of("state", bankState)
                : Map.of("state", bankState, "bank_txn_id", bankTxnId);
        payments.post().uri("/internal/transactions/{ref}/resolve", reference).body(body).retrieve()
                .toBodilessEntity();
    }

    /** Repeating a payout with the same reference returns the first result, so this is safe to retry. */
    public Payout payout(String reference, PayoutAccount to, long amount) {
        return bank.post().uri("/bank/payouts").body(Map.of("settlement_reference", reference, "account", to.account(),
                "ifsc", to.ifsc(), "amount", amount)).retrieve().body(Payout.class);
    }

    public String bankReport(LocalDate date) {
        return bank.get().uri("/bank/reports/{d}", date).retrieve().body(String.class);
    }
}
