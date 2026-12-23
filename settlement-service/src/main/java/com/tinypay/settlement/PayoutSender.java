package com.tinypay.settlement;

import com.tinypay.settlement.Clients.Payout;
import com.tinypay.settlement.Clients.PayoutAccount;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

/** Sends money to merchants. Anything not confirmed is tried again next run, under the same reference. */
@Component
public class PayoutSender {

    private static final Logger log = LoggerFactory.getLogger(PayoutSender.class);

    private final SettlementRepository settlements;
    private final Clients clients;

    public PayoutSender(SettlementRepository settlements, Clients clients) {
        this.settlements = settlements;
        this.clients = clients;
    }

    public void sendAll() {
        for (Settlement s : settlements.unpaid()) {
            try {
                send(s);
            } catch (RestClientException e) {
                // No usable reply: it may have been paid, so it stays PROCESSING rather than FAILED.
                log.warn("Payout {} not confirmed, will retry", s.id(), e);
            }
        }
    }

    private void send(Settlement s) {
        PayoutAccount to = clients.payoutAccount(s.merchantId());
        if (!"APPROVED".equals(to.kycStatus())) {
            settlements.mark(s.id(), "FAILED", "KYC is not approved");
            return;
        }
        if (to.account() == null) {
            settlements.mark(s.id(), "FAILED", "No settlement bank account");
            return;
        }
        settlements.mark(s.id(), "PROCESSING", null);
        Payout payout = clients.payout(s.bankReference(), to, s.net());
        if ("PROCESSED".equals(payout.status())) {
            settlements.paid(s.bankReference(), payout.bankTxnId());
        } else {
            settlements.mark(s.id(), "FAILED", "Rejected by the bank");
        }
    }
}
