// Runs a whole day in the life of a payment against the running stack: node scripts/e2e.mjs
import assert from 'node:assert/strict';
import { createHmac, randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';

const env = Object.fromEntries(readFileSync(new URL('../.env', import.meta.url), 'utf8').split(/\r?\n/)
  .filter(l => /^[A-Z_]+=/.test(l)).map(l => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1)]));
const TINYPAY = 'http://localhost:8080';
const SHOP = 'http://localhost:7000';
const BANK = 'http://localhost:9100';
const today = new Date(Date.now() + 5.5 * 3600e3).toISOString().slice(0, 10);
const started = Date.now();
const step = text => console.log(`${((Date.now() - started) / 1000).toFixed(1).padStart(5)}s  ${text}`);

async function call(method, url, { body, headers, expect = [200, 201, 202, 204] } = {}) {
  const response = await fetch(url, { method, redirect: 'manual',
    headers: { ...(body ? { 'Content-Type': 'application/json' } : {}), ...headers }, body: body && JSON.stringify(body) });
  const text = await response.text();
  assert.ok([expect].flat().includes(response.status), `${method} ${url} gave ${response.status}: ${text.slice(0, 300)}`);
  try { return JSON.parse(text); } catch { return { location: response.headers.get('location'), text }; }
}
async function until(what, check, seconds = 30) {
  const deadline = Date.now() + seconds * 1000;
  for (;;) {
    const value = await check();
    if (value) return value;
    assert.ok(Date.now() < deadline, `Timed out waiting for: ${what}`);
    await new Promise(r => setTimeout(r, 400));
  }
}

const bearer = s => ({ Authorization: 'Bearer ' + s.access_token });
const admin = bearer(await call('POST', TINYPAY + '/dashboard/auth/login', { body: { email: env.ADMIN_EMAIL, password: env.ADMIN_PASSWORD } }));

// A new merchant every run, so today's settlement always starts from nothing.
const email = `e2e-${randomUUID().slice(0, 8)}@example.com`;
const me = bearer(await call('POST', TINYPAY + '/dashboard/auth/signup', { body: { email, password: randomUUID(), business_name: 'End to End Stationers' } }));
await call('PUT', TINYPAY + '/dashboard/profile/bank-account', { headers: me, body: { account: '000111222333', ifsc: 'MOCK0000001' } });
const { id: merchantId } = (await call('GET', TINYPAY + '/admin/merchants', { headers: admin })).find(m => m.email === email);
await call('PUT', TINYPAY + '/admin/merchants/' + merchantId, { headers: admin, body: { kyc_status: 'APPROVED' } });
const key = await call('POST', TINYPAY + '/dashboard/api-keys', { headers: me });
const { signing_secret: signingSecret } = await call('GET', TINYPAY + '/dashboard/signing-secret', { headers: me });
const auth = { Authorization: 'Basic ' + Buffer.from(key.key_id + ':' + key.key_secret).toString('base64') };
step('merchant signed up, approved and holding an API key');

const newOrder = (amount, idempotencyKey = randomUUID()) => call('POST', TINYPAY + '/v1/orders',
  { headers: { ...auth, 'Idempotency-Key': idempotencyKey }, body: { amount, currency: 'INR' } });
const payment = id => call('GET', TINYPAY + '/v1/payments/' + id, { headers: auth });
async function pay(orderId, method, body, keyId = key.key_id) {
  const session = await call('POST', TINYPAY + '/checkout/api/session', { body: { order_id: orderId, key_id: keyId } });
  return call('POST', TINYPAY + '/checkout/api/pay/' + method, { headers: { Authorization: 'Bearer ' + session.token }, body });
}
const card = number => ({ number, exp_month: 12, exp_year: 30, cvv: '123' });

// Started first because the answer only comes from the status inquiry, about 30 seconds later.
const lostOrder = await newOrder(30_000);
const lost = pay(lostOrder.id, 'card', card('4000000000000119'));

await call('POST', TINYPAY + '/v1/orders', { headers: { Authorization: 'Basic eDp5' }, body: { amount: 1 }, expect: 401 });
await call('GET', TINYPAY + '/internal/transactions?date=' + today, { headers: { ...auth, 'X-Internal-Token': 'guess' }, expect: 404 });
await call('GET', TINYPAY + '/admin/merchants', { headers: me, expect: 403 });
step('wrong key, internal path and admin path are all refused');

const sameKey = randomUUID();
const orders = await Promise.all(Array.from({ length: 10 }, () => call('POST', TINYPAY + '/v1/orders',
  { headers: { ...auth, 'Idempotency-Key': sameKey }, body: { amount: 100_000, currency: 'INR' }, expect: [201, 200, 409] })));
assert.equal(new Set(orders.map(o => o.id).filter(Boolean)).size, 1);
step('ten identical requests created one order');

const order = orders.find(o => o.id);
const paid = await pay(order.id, 'card', card('4111 1111 1111 1111'));
assert.equal(paid.state, 'SUCCESS');
assert.equal(paid.signature, createHmac('sha256', signingSecret).update(order.id + '|' + paid.payment_id).digest('hex'));
await call('POST', TINYPAY + '/checkout/api/session', { body: { order_id: order.id, key_id: key.key_id } });
step('card payment captured, redirect signature is correct');

const declined = await pay((await newOrder(5_000)).id, 'card', card('4000000000000002'));
assert.equal(declined.error_code, 'INSUFFICIENT_FUNDS');
const upi = await pay((await newOrder(50_000)).id, 'upi', { vpa: 'success@okmock' });
await until('the UPI payment', async () => (await payment(upi.payment_id)).status === 'CAPTURED');
step('declined card failed cleanly, UPI payment captured by callback');

const refund = await call('POST', `${TINYPAY}/v1/payments/${paid.payment_id}/refunds`,
  { headers: { ...auth, 'Idempotency-Key': randomUUID() }, body: { amount: 20_000 } });
await until('the refund', async () => (await call('GET', TINYPAY + '/v1/refunds/' + refund.id, { headers: auth })).status === 'PROCESSED');
await call('POST', `${TINYPAY}/v1/payments/${paid.payment_id}/refunds`,
  { headers: { ...auth, 'Idempotency-Key': randomUUID() }, body: { amount: 80_001 }, expect: [400, 409, 422] });
step('partial refund paid, refunding more than was left is refused');

// The shop: only what BookNook itself would do, ending with a verified webhook.
const bought = await until('BookNook to connect', async () => {
  const r = await fetch(SHOP + '/buy', { method: 'POST', redirect: 'manual', body: new URLSearchParams({ book: 'rain' }) });
  const to = r.headers.get('location');
  return to?.includes('/checkout') && new URL(to).searchParams;
});
const shopPaid = await pay(bought.get('order_id'), 'card', card('5555555555554444'), bought.get('key_id'));
await call('GET', shopPaid.redirect_url, { expect: 303 });
await call('GET', shopPaid.redirect_url.replace(/.$/, c => c === '0' ? '1' : '0'), { expect: 400 });
const shopOrder = await until('the webhook', async () => {
  const o = await call('GET', SHOP + '/api/orders/' + bought.get('order_id'));
  return o.paid && o;
});
assert.equal(shopOrder.log.filter(l => l === 'Webhook: payment.captured').length, 1);
step('BookNook got its webhook once, a forged redirect was refused');

const unsure = await lost;
assert.equal(unsure.state, 'PROCESSING');
await until('the inquiry to settle the lost reply', async () => (await payment(unsure.payment_id)).status === 'CAPTURED', 60);
step('payment with a lost bank reply was resolved to captured, charged once');

const all = await Promise.all([paid, upi, unsure].map(p => payment(p.payment_id)));
const owed = all.reduce((sum, p) => sum + p.amount - p.fee - p.gst, 0) - 20_000;
const balance = async () => (await call('GET', TINYPAY + '/v1/balance', { headers: auth })).balance;
await until('the ledger to catch up', async () => await balance() === owed);
step(`ledger owes the merchant exactly ${owed} paise`);

const stats = await call('GET', TINYPAY + '/dashboard/stats', { headers: me });
assert.deepEqual([stats.volume, stats.payment_count, stats.failures[0].error_code], [180_000, 4, 'INSUFFICIENT_FUNDS']);
step('dashboard totals agree');

const settle = () => call('POST', TINYPAY + '/admin/settlements/run?date=' + today, { headers: admin });
const mySettlements = () => call('GET', TINYPAY + '/v1/settlements', { headers: auth });
await until('the settlement', async () => {
  const [s] = await mySettlements();
  if (s) return true;
  assert.equal((await settle()).status, 'COMPLETED');
}, 60);
await settle();
const [settlement, ...others] = await mySettlements();
assert.equal(others.length, 0);
assert.deepEqual([settlement.net, settlement.status], [owed, 'PROCESSED']);
await until('the balance to reach zero', async () => await balance() === 0);
step('settled once although the job ran twice, balance is now zero');

const bank = { 'X-Internal-Token': env.BANK_API_KEY };
const detail = await call('GET', `${TINYPAY}/dashboard/payments/${paid.payment_id}/detail`, { headers: me });
const reference = detail.bank_reference;
const reconcile = async () => {
  const report = await call('POST', TINYPAY + '/admin/recon/run?date=' + today, { headers: admin });
  return { matched: report.run.matched, mine: report.exceptions.find(i => i.reference === reference) };
};
const tamper = amount => call('POST', `${BANK}/admin/transactions/${reference}/tamper`, { headers: bank, body: { amount, delete: false } });
assert.equal((await reconcile()).mine, undefined);
await tamper(99_999);
assert.equal((await reconcile()).mine?.category, 'AMOUNT_MISMATCH');
await tamper(100_000);
const last = await reconcile();
assert.equal(last.mine, undefined);
step(`reconciliation matched ${last.matched} and caught a changed amount`);

const invariants = await call('GET', TINYPAY + '/admin/ledger/invariants', { headers: admin });
assert.deepEqual(invariants, { ok: true, violations: [] });
step('ledger balances. All checks passed.');
