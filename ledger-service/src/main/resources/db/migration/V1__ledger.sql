CREATE TABLE ledger_accounts (
  id        VARCHAR(80) PRIMARY KEY,          -- e.g. merchant_balance:3f2a...
  type      VARCHAR(10) NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'REVENUE', 'EXPENSE')),
  currency  VARCHAR(3) NOT NULL DEFAULT 'INR',
  balance   BIGINT NOT NULL DEFAULT 0         -- cached; changed only together with new entries
);

CREATE TABLE journal_transactions (
  id           UUID PRIMARY KEY,
  source_type  VARCHAR(20) NOT NULL,
  source_id    VARCHAR(40) NOT NULL,
  description  VARCHAR(255),
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (source_type, source_id)             -- one journal per source event, however often it arrives
);

CREATE TABLE journal_entries (
  id             BIGSERIAL PRIMARY KEY,
  transaction_id UUID NOT NULL REFERENCES journal_transactions(id),
  account_id     VARCHAR(80) NOT NULL REFERENCES ledger_accounts(id),
  direction      CHAR(1) NOT NULL CHECK (direction IN ('D', 'C')),
  amount         BIGINT NOT NULL CHECK (amount > 0),
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_entries_transaction ON journal_entries(transaction_id);
CREATE INDEX idx_entries_account ON journal_entries(account_id);

CREATE TABLE shedlock (
  name       VARCHAR(64) PRIMARY KEY,
  lock_until TIMESTAMP NOT NULL,
  locked_at  TIMESTAMP NOT NULL,
  locked_by  VARCHAR(255) NOT NULL
);

-- Append-only, enforced by the database: the application login gets no UPDATE or DELETE on the journal.
GRANT SELECT, INSERT ON journal_transactions, journal_entries TO ledger_app;
GRANT USAGE ON SEQUENCE journal_entries_id_seq TO ledger_app;
GRANT SELECT, INSERT, UPDATE (balance) ON ledger_accounts TO ledger_app;
GRANT SELECT, INSERT, UPDATE ON shedlock TO ledger_app;
