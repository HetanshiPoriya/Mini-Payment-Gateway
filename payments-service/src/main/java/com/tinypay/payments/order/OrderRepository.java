package com.tinypay.payments.order;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface OrderRepository extends JpaRepository<Order, String>, JpaSpecificationExecutor<Order> {

    Optional<Order> findByIdAndMerchantId(String id, UUID merchantId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> lock(String id);

    /** An order with a payment still in flight is left alone until that payment is decided. */
    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE orders o SET status = 'EXPIRED', version = version + 1
            WHERE o.status IN ('CREATED', 'ATTEMPTED') AND o.expires_at < now()
              AND NOT EXISTS (SELECT 1 FROM payments p WHERE p.order_id = o.id
                              AND p.status IN ('CREATED', 'PENDING', 'AUTHORIZED'))""")
    int expireOverdue();
}
