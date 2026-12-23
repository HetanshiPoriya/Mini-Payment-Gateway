-- After a load test: did anyone pay twice, and do the books agree with the payments?
\echo 'Orders with more than one successful payment (must be 0)'
SELECT count(*) FROM (SELECT order_id FROM payments.payments
  WHERE status IN ('CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED') GROUP BY order_id HAVING count(*) > 1) x;
\echo 'Payments by status'
SELECT status, count(*) FROM payments.payments GROUP BY status ORDER BY 2 DESC;
\echo 'Paid payments without exactly one ledger posting (0 once consumers have caught up)'
SELECT count(*) FROM payments.payments p LEFT JOIN ledger.journal_transactions j
  ON j.source_type = 'PAYMENT_CAPTURE' AND j.source_id = p.id
  WHERE p.status IN ('CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED') AND j.id IS NULL;
\echo 'Ledger debits minus credits (must be 0)'
SELECT sum(CASE direction WHEN 'D' THEN amount ELSE -amount END) FROM ledger.journal_entries;
