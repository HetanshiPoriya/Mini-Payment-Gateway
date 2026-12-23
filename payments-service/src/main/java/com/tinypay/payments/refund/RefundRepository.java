package com.tinypay.payments.refund;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface RefundRepository extends JpaRepository<Refund, String>, JpaSpecificationExecutor<Refund> {

    Optional<Refund> findByIdAndMerchantId(String id, UUID merchantId);

    Optional<Refund> findByBankReference(String bankReference);

    List<Refund> findByPaymentIdOrderByCreatedAt(String paymentId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Refund r where r.id = :id")
    Optional<Refund> lock(String id);

    @Query("select r.paymentId from Refund r where r.id = :id")
    Optional<String> paymentIdOf(String id);

    @Query("""
            select coalesce(sum(r.amount), 0) from Refund r
            where r.paymentId = :paymentId and r.status = com.tinypay.payments.refund.RefundStatus.PROCESSED""")
    long totalProcessed(String paymentId);

    @Query("""
            select r.id from Refund r
            where r.status in (com.tinypay.payments.refund.RefundStatus.CREATED,
                               com.tinypay.payments.refund.RefundStatus.PENDING)
              and r.nextInquiryAt <= :now order by r.nextInquiryAt""")
    List<String> dueForInquiry(Instant now, Limit limit);

    @Query("select r from Refund r where r.createdAt >= :from and r.createdAt < :to")
    List<Refund> createdBetween(Instant from, Instant to);
}
