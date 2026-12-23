# Decisions

Short notes on choices that are not obvious from the code.

**An unknown bank answer is PENDING, never FAILED.** After a timeout the customer may have been
charged. Marking it failed would invite a second payment. A job asks the bank again after 20 s, 30 s,
1 min, 2 min and 5 min; the nightly reconciliation settles whatever is left.

**A database index prevents double charges.** `uq_one_success_per_order` allows one live payment per
order. Application checks give a friendly message, but the index is what holds under concurrency.

**Idempotency lives in PostgreSQL, not Redis.** For database-only work the stored reply commits in the
same transaction as the result, so a crash cannot leave one without the other.

**Events go through an outbox.** The event row commits with the state change and a publisher sends it to
Kafka afterwards. Delivery is at least once, so every consumer ignores repeats using a unique key.

**The ledger is append-only by permission.** The service's database login has no UPDATE or DELETE on
journal rows. A failed refund is undone by posting the opposite entry.

**Refunds take the money from the merchant's balance immediately,** before the bank confirms, so the same
money cannot also be settled. Fees are kept on refunds.

**A merchant balance can go negative.** If refunds exceed sales, nothing is paid out and the shortfall is
carried into the next settlement.

**Card numbers are stored encrypted, in a separate schema with its own login.** The rest of the system
sees a fingerprint and the last four digits. The CVV is never stored. Logs are masked as a last line of defence.

**Webhook URLs are checked on every delivery,** not only when saved, because DNS can change to point at an
internal address later. Redirects are not followed.

**The gateway accepts plain paths only.** An encoded path could match a public route at the gateway and
decode to an internal one behind it.

**Overload is bounded, not queued.** An early load test ran the merchant service out of memory: hundreds of
requests missed the key cache together and each started its own slow hash check. Identical checks now
share one call, connections per service are capped, waiting for a database connection fails after 5 s,
and a process that runs out of memory exits and is restarted.

**No work on the Redis reply thread.** The gateway handles requests on worker threads after each Redis
reply. Doing it on the reply thread made idle Redis look slow and tripped its timeouts.

## Different from the original plan

- The checkout session is a signed token, and orders are locked in the database, so no Redis keys are used for either.
- Whether a payment has been settled is recorded by the settlement service, not on the payment.
- Saved cards, payment links, disputes, several currencies, several banks and a 3-D Secure step are not built.

## Not measured

- Webhook success after an endpoint has been down for ten minutes. Retry behaviour is covered by tests with short waits.
- Spring Boot 3.5 was chosen for its maturity. Before any serious use, move to a release that still gets free security updates.
