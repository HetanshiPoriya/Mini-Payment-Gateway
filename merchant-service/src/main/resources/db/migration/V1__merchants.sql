CREATE TABLE pricing_plans (
  id              UUID PRIMARY KEY,
  name            VARCHAR(50) NOT NULL UNIQUE,
  card_fee_bps    INT NOT NULL CHECK (card_fee_bps BETWEEN 0 AND 10000),   -- 200 = 2.00%
  upi_fee_bps     INT NOT NULL CHECK (upi_fee_bps BETWEEN 0 AND 10000),
  fixed_fee_paise INT NOT NULL DEFAULT 0 CHECK (fixed_fee_paise >= 0),
  gst_bps         INT NOT NULL DEFAULT 1800 CHECK (gst_bps BETWEEN 0 AND 10000)
);

INSERT INTO pricing_plans (id, name, card_fee_bps, upi_fee_bps, fixed_fee_paise) VALUES
  ('00000000-0000-0000-0000-000000000001', 'Standard', 200, 100, 0),
  ('00000000-0000-0000-0000-000000000002', 'Volume',   150,  50, 0),
  ('00000000-0000-0000-0000-000000000003', 'Starter',  200, 100, 200);

CREATE TABLE merchants (
  id                  UUID PRIMARY KEY,
  email               VARCHAR(255) NOT NULL UNIQUE,
  password_hash       VARCHAR(255) NOT NULL,
  role                VARCHAR(10)  NOT NULL DEFAULT 'MERCHANT' CHECK (role IN ('MERCHANT', 'ADMIN')),
  business_name       VARCHAR(150) NOT NULL,
  category            VARCHAR(50),
  website             VARCHAR(255),
  kyc_status          VARCHAR(15)  NOT NULL DEFAULT 'PENDING'
                      CHECK (kyc_status IN ('PENDING', 'APPROVED', 'REJECTED')),
  settlement_acct_enc BYTEA,
  settlement_last4    VARCHAR(4),
  settlement_ifsc     VARCHAR(11),
  pricing_plan_id     UUID NOT NULL REFERENCES pricing_plans(id),
  max_txn_paise       BIGINT NOT NULL DEFAULT 10000000,       -- risk limit, Rs 1,00,000
  signing_secret_enc  BYTEA NOT NULL,                         -- encrypted, not hashed: needed to compute HMACs
  created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE api_keys (
  key_id       VARCHAR(40) PRIMARY KEY,
  merchant_id  UUID NOT NULL REFERENCES merchants(id),
  secret_hash  VARCHAR(255) NOT NULL,
  mode         VARCHAR(4)  NOT NULL DEFAULT 'TEST',
  status       VARCHAR(10) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'EXPIRING', 'REVOKED')),
  expires_at   TIMESTAMPTZ,
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_used_at TIMESTAMPTZ
);
CREATE INDEX idx_api_keys_merchant ON api_keys(merchant_id);

CREATE TABLE webhook_endpoints (
  id          UUID PRIMARY KEY,
  merchant_id UUID NOT NULL REFERENCES merchants(id),
  url         VARCHAR(500) NOT NULL,
  events      TEXT[] NOT NULL,
  secret_enc  BYTEA NOT NULL,
  active      BOOLEAN NOT NULL DEFAULT true,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_webhook_endpoints_merchant ON webhook_endpoints(merchant_id);

CREATE TABLE refresh_tokens (
  token_hash  CHAR(64) PRIMARY KEY,
  merchant_id UUID NOT NULL REFERENCES merchants(id),
  expires_at  TIMESTAMPTZ NOT NULL
);
