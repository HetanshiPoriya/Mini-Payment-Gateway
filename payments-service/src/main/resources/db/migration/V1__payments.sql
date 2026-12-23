CREATE TABLE orders (
  id              VARCHAR(30) PRIMARY KEY,
  merchant_id     UUID NOT NULL,
  merchant_name   VARCHAR(150) NOT NULL,
  amount          BIGINT NOT NULL CHECK (amount >= 100),
  amount_paid     BIGINT NOT NULL DEFAULT 0,
  currency        VARCHAR(3) NOT NULL DEFAULT 'INR',
  receipt         VARCHAR(64),
  notes           JSONB,
  callback_url    VARCHAR(500),
  capture_mode    VARCHAR(6) NOT NULL DEFAULT 'AUTO' CHECK (capture_mode IN ('AUTO', 'MANUAL')),
  status          VARCHAR(10) NOT NULL CHECK (status IN ('CREATED', 'ATTEMPTED', 'PAID', 'EXPIRED')),
  attempts        INT NOT NULL DEFAULT 0,
  -- pricing is copied here when the order is created, so a later plan change
  -- (or a merchant service outage) cannot affect the fee
  card_fee_bps    INT NOT NULL,
  upi_fee_bps     INT NOT NULL,
  fixed_fee_paise INT NOT NULL,
  gst_bps         INT NOT NULL,
  max_txn_paise   BIGINT NOT NULL,
  expires_at      TIMESTAMPTZ NOT NULL,
  created_at      TIMESTAMPTZ NOT NULL,
  version         BIGINT NOT NULL DEFAULT 0,
  UNIQUE (merchant_id, receipt)
);
CREATE INDEX idx_orders_merchant_time ON orders(merchant_id, created_at DESC, id DESC);
CREATE INDEX idx_orders_open ON orders(expires_at) WHERE status IN ('CREATED', 'ATTEMPTED');

CREATE TABLE payments (
  id               VARCHAR(30) PRIMARY KEY,
  order_id         VARCHAR(30) NOT NULL REFERENCES orders(id),
  merchant_id      UUID NOT NULL,
  amount           BIGINT NOT NULL CHECK (amount > 0),
  currency         VARCHAR(3) NOT NULL,
  method           VARCHAR(5) NOT NULL CHECK (method IN ('CARD', 'UPI')),
  status           VARCHAR(20) NOT NULL,
  pending_action   VARCHAR(8) CHECK (pending_action IN ('CAPTURE', 'VOID')),
  card_token       VARCHAR(30),
  card_last4       VARCHAR(4),
  card_network     VARCHAR(10),
  card_fingerprint VARCHAR(64),
  vpa              VARCHAR(100),
  bank_reference   VARCHAR(30) NOT NULL UNIQUE,
  bank_txn_id      VARCHAR(50),
  error_code       VARCHAR(40),
  error_message    VARCHAR(255),
  risk_score       INT,
  risk_reasons     JSONB,
  fee              BIGINT,
  gst              BIGINT,
  amount_refunded  BIGINT NOT NULL DEFAULT 0,       -- includes refunds still in progress
  inquiry_attempts INT NOT NULL DEFAULT 0,
  next_inquiry_at  TIMESTAMPTZ,
  authorized_at    TIMESTAMPTZ,
  captured_at      TIMESTAMPTZ,
  created_at       TIMESTAMPTZ NOT NULL,
  version          BIGINT NOT NULL DEFAULT 0,
  CHECK (amount_refunded BETWEEN 0 AND amount)
);
CREATE INDEX idx_payments_merchant_time ON payments(merchant_id, created_at DESC, id DESC);
CREATE INDEX idx_payments_order ON payments(order_id);
CREATE INDEX idx_payments_created ON payments(created_at);
CREATE INDEX idx_payments_inquiry ON payments(next_inquiry_at)
  WHERE status IN ('CREATED', 'PENDING', 'AUTHORIZED');
-- At most ONE successful payment per order. The order lock should already ensure this;
-- the index makes it impossible.
CREATE UNIQUE INDEX uq_one_success_per_order ON payments(order_id)
  WHERE status IN ('AUTHORIZED', 'CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED');

CREATE TABLE payment_events (
  id          BIGSERIAL PRIMARY KEY,
  payment_id  VARCHAR(30) NOT NULL REFERENCES payments(id),
  from_status VARCHAR(20),
  to_status   VARCHAR(20) NOT NULL,
  reason      VARCHAR(255),
  actor       VARCHAR(30) NOT NULL,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_payment_events_payment ON payment_events(payment_id);

CREATE TABLE refunds (
  id               VARCHAR(30) PRIMARY KEY,
  payment_id       VARCHAR(30) NOT NULL REFERENCES payments(id),
  merchant_id      UUID NOT NULL,
  amount           BIGINT NOT NULL CHECK (amount > 0),
  status           VARCHAR(10) NOT NULL CHECK (status IN ('CREATED', 'PENDING', 'PROCESSED', 'FAILED')),
  reason           VARCHAR(255),
  bank_reference   VARCHAR(30) NOT NULL UNIQUE,
  error_code       VARCHAR(40),
  inquiry_attempts INT NOT NULL DEFAULT 0,
  next_inquiry_at  TIMESTAMPTZ,
  created_at       TIMESTAMPTZ NOT NULL,
  processed_at     TIMESTAMPTZ,
  version          BIGINT NOT NULL DEFAULT 0
);
CREATE INDEX idx_refunds_merchant_time ON refunds(merchant_id, created_at DESC, id DESC);
CREATE INDEX idx_refunds_payment ON refunds(payment_id);
CREATE INDEX idx_refunds_created ON refunds(created_at);
CREATE INDEX idx_refunds_open ON refunds(next_inquiry_at) WHERE status IN ('CREATED', 'PENDING');

CREATE TABLE blocked_cards (
  fingerprint VARCHAR(64) PRIMARY KEY,
  last4       VARCHAR(4) NOT NULL,
  reason      VARCHAR(255),
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE idempotency_keys (
  merchant_id   UUID         NOT NULL,
  idem_key      VARCHAR(255) NOT NULL,
  request_hash  CHAR(64)     NOT NULL,
  status        VARCHAR(12)  NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
  response_code INT,
  response_body JSON,                               -- JSON, not JSONB: replays keep the exact text
  created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
  PRIMARY KEY (merchant_id, idem_key)
);
CREATE INDEX idx_idempotency_age ON idempotency_keys(created_at);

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
