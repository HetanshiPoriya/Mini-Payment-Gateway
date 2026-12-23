package com.tinypay.payments;

import com.tinypay.payments.bank.BankConnector;
import com.tinypay.payments.bank.BankReply;
import com.tinypay.payments.bank.BankState;
import com.tinypay.payments.bank.BankTimeoutException;
import com.tinypay.payments.bank.BankUnavailableException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** An in-memory bank whose next replies a test can script. Like a real one, it is idempotent by reference. */
class FakeBank implements BankConnector {

    enum Fault { UNAVAILABLE, LOST_REQUEST, LOST_REPLY }

    final Map<String, BankReply> books = new ConcurrentHashMap<>();
    final Map<String, Fault> faults = new ConcurrentHashMap<>();
    final Set<String> declineNext = ConcurrentHashMap.newKeySet();
    final AtomicInteger authorizations = new AtomicInteger();

    /** The next call of this operation goes wrong, once. */
    void failNext(String operation, Fault fault) {
        faults.put(operation, fault);
    }

    void reset() {
        books.clear();
        faults.clear();
        declineNext.clear();
        authorizations.set(0);
    }

    @Override
    public BankReply authorize(String reference, long amount, String pan, String expiry, String cvv) {
        return run("authorize", () -> {
            authorizations.incrementAndGet();
            return books.computeIfAbsent(reference, r -> pan.endsWith("0002")
                    ? new BankReply(BankState.FAILED, "B" + r, "INSUFFICIENT_FUNDS")
                    : new BankReply(BankState.AUTHORIZED, "B" + r, null));
        });
    }

    @Override
    public BankReply capture(String reference, long amount) {
        return run("capture", () -> books.compute(reference, (r, b) -> b.state() == BankState.AUTHORIZED
                ? new BankReply(BankState.CAPTURED, b.bankTxnId(), null) : b));
    }

    @Override
    public BankReply voidAuth(String reference) {
        return run("void", () -> books.compute(reference, (r, b) -> b.state() == BankState.AUTHORIZED
                ? new BankReply(BankState.VOIDED, b.bankTxnId(), null) : b));
    }

    @Override
    public BankReply refund(String refundReference, String bankTxnId, long amount) {
        return run("refund", () -> books.computeIfAbsent(refundReference, r -> declineNext.remove("refund")
                ? new BankReply(BankState.FAILED, "B" + r, "REFUND_NOT_ALLOWED")
                : new BankReply(BankState.PROCESSED, "B" + r, null)));
    }

    @Override
    public BankReply upiCollect(String reference, long amount, String vpa, Duration expiry) {
        return run("upi", () -> books.computeIfAbsent(reference,
                r -> new BankReply(BankState.PENDING, "B" + r, null)));
    }

    @Override
    public BankReply status(String reference) {
        return books.getOrDefault(reference, BankReply.of(BankState.NOT_FOUND));
    }

    private BankReply run(String operation, java.util.function.Supplier<BankReply> work) {
        Fault fault = faults.remove(operation);
        if (fault == Fault.UNAVAILABLE) {
            throw new BankUnavailableException("scripted", null);
        }
        if (fault == Fault.LOST_REQUEST) {
            throw new BankTimeoutException("scripted", null);
        }
        BankReply reply = work.get();
        if (fault == Fault.LOST_REPLY) {
            throw new BankTimeoutException("scripted", null);
        }
        return reply;
    }
}
