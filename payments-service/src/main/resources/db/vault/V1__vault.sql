CREATE TABLE card_vault (
  token        VARCHAR(30) PRIMARY KEY,
  iv           BYTEA NOT NULL,
  pan_enc      BYTEA NOT NULL,
  exp_month    SMALLINT NOT NULL,
  exp_year     SMALLINT NOT NULL,
  fingerprint  CHAR(64) NOT NULL,
  last4        CHAR(4) NOT NULL,
  network      VARCHAR(10) NOT NULL,
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- There is no column for the CVV, by design.
