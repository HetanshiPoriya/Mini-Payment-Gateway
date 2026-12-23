-- Our own copy of what can be settled, filled from Kafka events.
CREATE TABLE settleable_items (
  item_type   VARCHAR(8) NOT NULL CHECK (item_type IN ('PAYMENT', 'REFUND')),
  item_id     VARCHAR(30) NOT NULL,
  merchant_id UUID NOT NULL,
  amount      BIGINT NOT NULL CHECK (amount > 0),
  fee         BIGINT NOT NULL DEFAULT 0,
  gst         BIGINT NOT NULL DEFAULT 0,
  day         DATE NOT NULL,                       -- captured or refunded on, in Indian time
  settled     BOOLEAN NOT NULL DEFAULT false,
  PRIMARY KEY (item_type, item_id)
);
CREATE INDEX idx_items_open ON settleable_items(merchant_id, day) WHERE NOT settled;

CREATE TABLE settlements (
  id             VARCHAR(30) PRIMARY KEY,
  merchant_id    UUID NOT NULL,
  for_date       DATE NOT NULL,
  gross          BIGINT NOT NULL,
  refunds        BIGINT NOT NULL,
  fees           BIGINT NOT NULL,
  gst            BIGINT NOT NULL,
  carry_forward  BIGINT NOT NULL DEFAULT 0,        -- owed to us from the previous settlement
  net            BIGINT NOT NULL,                  -- negative: nothing paid, carried to the next one
  status         VARCHAR(12) NOT NULL
                 CHECK (status IN ('CREATED', 'CARRIED', 'PROCESSING', 'PROCESSED', 'FAILED')),
  bank_reference VARCHAR(30) NOT NULL UNIQUE,
  utr            VARCHAR(30),
  failure_reason VARCHAR(255),
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (merchant_id, for_date),
  CHECK (net = gross - refunds - fees - gst - carry_forward)
);
CREATE INDEX idx_settlements_latest ON settlements(merchant_id, created_at DESC);

CREATE TABLE settlement_items (
  settlement_id VARCHAR(30) NOT NULL REFERENCES settlements(id),
  item_type     VARCHAR(8) NOT NULL,
  item_id       VARCHAR(30) NOT NULL,
  amount        BIGINT NOT NULL,
  fee           BIGINT NOT NULL DEFAULT 0,
  gst           BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (item_type, item_id)                 -- a payment or refund is settled once, ever
);
CREATE INDEX idx_settlement_items_settlement ON settlement_items(settlement_id);

CREATE TABLE recon_runs (
  id                 UUID PRIMARY KEY,
  for_date           DATE NOT NULL,
  matched            INT NOT NULL,
  missing_at_bank    INT NOT NULL,
  missing_at_tinypay INT NOT NULL,
  amount_mismatch    INT NOT NULL,
  status_mismatch    INT NOT NULL,
  auto_resolved      INT NOT NULL,
  still_open         INT NOT NULL,
  matched_amount     BIGINT NOT NULL,
  created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_recon_runs_date ON recon_runs(for_date, created_at DESC);

CREATE TABLE recon_items (                         -- everything except plain matches
  run_id      UUID NOT NULL REFERENCES recon_runs(id),
  category    VARCHAR(25) NOT NULL,
  type        VARCHAR(10) NOT NULL,
  reference   VARCHAR(40) NOT NULL,
  our_amount  BIGINT,
  bank_amount BIGINT,
  our_status  VARCHAR(20),
  bank_status VARCHAR(20),
  resolved    BOOLEAN NOT NULL DEFAULT false
);
CREATE INDEX idx_recon_items_run ON recon_items(run_id);

CREATE TABLE outbox (
  id           BIGSERIAL PRIMARY KEY,
  topic        VARCHAR(60) NOT NULL,
  event_key    VARCHAR(60) NOT NULL,
  payload      TEXT NOT NULL,
  trace_parent VARCHAR(60),
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  published_at TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON outbox(id) WHERE published_at IS NULL;

CREATE TABLE shedlock (
  name       VARCHAR(64) PRIMARY KEY,
  lock_until TIMESTAMP NOT NULL,
  locked_at  TIMESTAMP NOT NULL,
  locked_by  VARCHAR(255) NOT NULL
);
