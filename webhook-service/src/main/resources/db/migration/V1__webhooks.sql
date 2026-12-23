CREATE TABLE webhook_events (
  id          VARCHAR(30) PRIMARY KEY,
  merchant_id UUID NOT NULL,
  type        VARCHAR(40) NOT NULL,
  payload     TEXT NOT NULL,                      -- the exact bytes we sign and send
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE webhook_deliveries (
  id               BIGSERIAL PRIMARY KEY,
  event_id         VARCHAR(30) NOT NULL REFERENCES webhook_events(id),
  endpoint_id      UUID NOT NULL,
  merchant_id      UUID NOT NULL,
  status           VARCHAR(10) NOT NULL DEFAULT 'PENDING'
                   CHECK (status IN ('PENDING', 'RETRYING', 'DELIVERED', 'FAILED')),
  attempts         INT NOT NULL DEFAULT 0,
  next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_status_code INT,
  last_error       VARCHAR(500),
  delivered_at     TIMESTAMPTZ,
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (event_id, endpoint_id)
);
CREATE INDEX idx_deliveries_due ON webhook_deliveries(next_attempt_at) WHERE status IN ('PENDING', 'RETRYING');
CREATE INDEX idx_deliveries_merchant ON webhook_deliveries(merchant_id, id DESC);

CREATE TABLE shedlock (
  name       VARCHAR(64) PRIMARY KEY,
  lock_until TIMESTAMP NOT NULL,
  locked_at  TIMESTAMP NOT NULL,
  locked_by  VARCHAR(255) NOT NULL
);
