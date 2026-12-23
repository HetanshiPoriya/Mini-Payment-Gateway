# TinyPay

A mini payment gateway for learning how payments really work: orders, card and UPI payments,
refunds, signed webhooks, a double-entry ledger, daily settlement and reconciliation, all running
against a mock bank.

> **Test mode only.** TinyPay never touches real money, real cards or real banks. Card numbers
> outside the well-known test ranges are refused.

## Run it

You need Docker with about 6 GB of memory, and Git Bash (or any bash) for the first step.

```bash
bash scripts/make-env.sh        # writes .env with random secrets, once
docker compose up --build -d    # the first build takes a few minutes
```

| What | Where |
|---|---|
| BookNook, the demo shop | http://localhost:7000 |
| Dashboard | http://localhost:8080 (log in with `DEMO_*` or `ADMIN_*` from `.env`) |
| Monitoring (optional) | `docker compose --profile monitoring up -d`, then Grafana on http://localhost:3000 (user `admin`, `GRAFANA_PASSWORD`), Prometheus on :9090, Zipkin on :9411 |

Buy a book, pay with a test card, and watch the shop hear about it through a signed webhook.

| Test value | What happens |
|---|---|
| `4111 1111 1111 1111`, `5555 5555 5555 4444` | Approved |
| `4000 0000 0000 0002` | Declined, insufficient funds |
| `4000 0000 0000 0069` | Declined, expired card |
| `4000 0000 0000 0119` | The bank charges the card but its reply is lost. Resolved about 30 seconds later |
| `success@okmock`, `failure@okmock`, `timeout@okmock` | UPI approved, refused, never answered |

Any future expiry date and any CVV will do.

## How it fits together

```
 customer ──► BookNook ──► gateway ──► merchant-service    accounts, API keys, webhook endpoints, dashboard pages
                 ▲            │
                 │            ├──────► payments-service ──► mock-bank    orders, checkout, card vault, refunds, risk
                 │            │              │ outbox
                 │            │              ▼
                 │            │            Kafka ──► ledger-service       double-entry books
                 │            │              ├─────► settlement-service   daily payouts, reconciliation
                 └────────────┼──────────────┴─────► webhook-service      signed delivery with retries
                              └──────► ledger, settlement and webhook services, for the dashboard
```

Java 21, Spring Boot, PostgreSQL (one schema and login per service), Redis, Kafka. The reasons
behind the main choices are in [docs/decisions.md](docs/decisions.md).

## The API in one minute

Create a key in the dashboard, then:

```bash
curl -u "$KEY_ID:$KEY_SECRET" http://localhost:8080/v1/orders \
  -H 'Idempotency-Key: my-order-1' -H 'Content-Type: application/json' \
  -d '{"amount": 49900, "currency": "INR"}'
```

Amounts are whole paise. Send the customer to `/checkout?order_id=...&key_id=...`.

| Call | Purpose |
|---|---|
| `POST /v1/orders`, `GET /v1/orders`, `GET /v1/orders/{id}`, `GET /v1/orders/{id}/payments` | Orders |
| `GET /v1/payments`, `GET /v1/payments/{id}` | Payments |
| `POST /v1/payments/{id}/capture`, `POST /v1/payments/{id}/void` | For orders created with `"capture_mode": "MANUAL"` |
| `POST /v1/payments/{id}/refunds`, `GET /v1/refunds`, `GET /v1/refunds/{id}` | Full or partial refunds |
| `GET /v1/balance`, `GET /v1/settlements`, `GET /v1/settlements/{id}` | Money owed and paid |

Every `POST` needs an `Idempotency-Key`. Repeating a request with the same key returns the first
answer; using the key for a different request gives 422.

**Check what you receive.** Redirects carry `HMAC-SHA256(signing_secret, order_id + "|" + payment_id)`.
Webhooks carry `X-TinyPay-Signature`, which is `HMAC-SHA256(webhook_secret, timestamp + "." + body)`;
refuse old timestamps and ignore event IDs you have already seen.
[Signatures.java](demo-merchant/src/main/java/com/booknook/Signatures.java) shows both.

## Tests

```bash
./mvnw verify            # 112 tests; needs Docker for PostgreSQL, Redis and Kafka
node scripts/e2e.mjs     # the whole flow against the running stack, under a minute
```

On a machine with 16 GB of memory, stop the stack before running `./mvnw verify`.

The load test needs the limits raised, because all its traffic comes from one address:

```bash
export KEY_RATE_LIMIT=1000000 CHECKOUT_RATE_LIMIT=1000000 RISK_MAX_CARD_ATTEMPTS=1000000 \
       RISK_MAX_IP_ATTEMPTS=1000000 RANDOM_TIMEOUT_RATE=0.05 TRACE_SAMPLING=0.05
docker compose up -d --wait
docker run --rm -i --network tinypay_default -e RATE=50 grafana/k6 run - < loadtest/checkout.js
docker compose exec -T postgres psql -U postgres tinypay < loadtest/verify.sql
```

## Measured results

One 16 GB laptop running the whole stack and the load generator. The mock bank declined 7% of
payments and lost 5% of its replies, and every order request was sent twice at the same moment.

| Target rate | Failed requests | Pay request p50 / p95 | Approved, of payments answered at once |
|---|---|---|---|
| 50 checkouts/s | 0% | 88 ms / 486 ms | 92.5% |
| 100 checkouts/s | under 0.01% | 4.8 s / 7.3 s | 90.3% |
| 200 checkouts/s | 23.6% | 8.4 s / 12.5 s | 86.6% |

So this setup is comfortable at 50/s and saturated at 100/s. The design goal of 200/s was **not**
reached on one laptop. The 200/s run was made on freshly started services.

In every run, including the overloaded ones:

| Check | Result |
|---|---|
| Orders charged twice | 0 |
| Duplicate orders from repeated requests | 0 |
| Ledger debits minus credits | 0 |
| Payments left waiting after a lost bank reply | 0, all resolved by the status inquiry (typically 32 s) |
| Reconciliation against the bank report | 12,595 of 12,595 matched |
| Building settlements for about 11,500 payments | 11 s |

## Layout

| Folder | Contents |
|---|---|
| `common` | IDs, signatures, encryption, outbox, error format, log masking |
| `gateway`, `*-service` | The services in the diagram |
| `mock-bank`, `demo-merchant` | The other two sides of a payment |
| `infra` | Database users, Prometheus alerts, Grafana dashboard |
| `scripts`, `loadtest` | Setup, end-to-end test, load test |
