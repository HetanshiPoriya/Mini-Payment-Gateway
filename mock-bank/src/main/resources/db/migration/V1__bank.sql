-- The bank's own books. TinyPay never reads this table; it only sees API replies and the daily report.
CREATE TABLE bank_transactions (
  reference     VARCHAR(40) PRIMARY KEY,           -- the caller's reference, which makes calls idempotent
  bank_txn_id   VARCHAR(50) NOT NULL UNIQUE,
  type          VARCHAR(10) NOT NULL CHECK (type IN ('CARD', 'UPI', 'REFUND', 'PAYOUT')),
  parent_txn_id VARCHAR(50) REFERENCES bank_transactions(bank_txn_id),
  amount        BIGINT NOT NULL CHECK (amount > 0),
  status        VARCHAR(12) NOT NULL,              -- PENDING | AUTHORIZED | CAPTURED | VOIDED | PROCESSED | FAILED
  error_code    VARCHAR(40),
  instrument    VARCHAR(100),                      -- masked card, UPI ID or masked account
  upi_outcome   VARCHAR(12),                       -- what the customer will decide, and when
  respond_at    TIMESTAMPTZ,
  expires_at    TIMESTAMPTZ,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_bank_created ON bank_transactions(created_at);
CREATE INDEX idx_bank_upi_waiting ON bank_transactions(respond_at) WHERE status = 'PENDING';
CREATE INDEX idx_bank_parent ON bank_transactions(parent_txn_id);
