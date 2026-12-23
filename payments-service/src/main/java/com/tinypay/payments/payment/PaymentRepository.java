package com.tinypay.payments.payment;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface PaymentRepository extends JpaRepository<Payment, String>, JpaSpecificationExecutor<Payment> {

    Optional<Payment> findByIdAndMerchantId(String id, UUID merchantId);

    Optional<Payment> findByBankReference(String bankReference);

    List<Payment> findByOrderIdOrderByCreatedAt(String orderId);

    boolean existsByOrderIdAndStatusIn(String orderId, Collection<PaymentStatus> statuses);

    long countByOrderIdAndStatus(String orderId, PaymentStatus status);

    @Query("select p.orderId from Payment p where p.id = :id")
    Optional<String> orderIdOf(String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> lock(String id);

    /**
     * Payments whose real state we should ask the bank about: no final answer yet, a capture or void
     * that was never confirmed, or a CREATED row left behind by a crash.
     */
    @Query("""
            select p.id from Payment p
            where (p.status = com.tinypay.payments.payment.PaymentStatus.PENDING and p.nextInquiryAt <= :now)
               or (p.status = com.tinypay.payments.payment.PaymentStatus.AUTHORIZED
                   and p.pendingAction is not null and p.nextInquiryAt <= :now)
               or (p.status = com.tinypay.payments.payment.PaymentStatus.CREATED and p.createdAt <= :stuckBefore)
            order by p.nextInquiryAt""")
    List<String> dueForInquiry(Instant now, Instant stuckBefore, Limit limit);

    @Query("""
            select p.id from Payment p
            where p.status = com.tinypay.payments.payment.PaymentStatus.AUTHORIZED
              and p.pendingAction is null and p.authorizedAt < :before""")
    List<String> authorizedBefore(Instant before, Limit limit);

    @Query("select p from Payment p where p.createdAt >= :from and p.createdAt < :to")
    List<Payment> createdBetween(Instant from, Instant to);
}
