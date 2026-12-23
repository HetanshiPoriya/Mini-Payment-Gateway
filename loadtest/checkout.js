// Checkouts at a fixed rate, with every order request sent twice under one idempotency key.
// See README.md for how to run it.
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://gateway:8080';
const RATE = Number(__ENV.RATE || 200);
const paid = new Rate('payments_succeeded');
const unsure = new Counter('payments_waiting_for_bank');
const payTime = new Trend('pay_ms', true);
const twoOrders = new Counter('duplicate_orders');

export const options = {
  scenarios: {
    checkout: { executor: 'ramping-arrival-rate', startRate: 20, timeUnit: '1s', preAllocatedVUs: 300, maxVUs: 900,
      stages: [{ duration: '15s', target: RATE }, { duration: __ENV.DURATION || '40s', target: RATE }], gracefulStop: '20s' },
  },
  thresholds: { duplicate_orders: ['count==0'], http_req_failed: ['rate<0.01'], checks: ['rate>0.99'] },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

const json = { 'Content-Type': 'application/json' };
const post = (path, body, headers) => http.post(BASE + path, JSON.stringify(body), { headers: { ...json, ...headers }, tags: { name: path } });

export function setup() {
  const signup = post('/dashboard/auth/signup', { email: `load-${Date.now()}@example.com`, password: `Load-${Math.random()}-${Date.now()}`, business_name: 'Load Test Shop' });
  const key = post('/dashboard/api-keys', {}, { Authorization: 'Bearer ' + signup.json('access_token') }).json();
  return { keyId: key.key_id, keySecret: key.key_secret };
}

// Only recognised test ranges are accepted, so vary the digits after one of those.
function randomCard() {
  const digits = [4, 1, 1, 1, 1, 1];
  while (digits.length < 15) digits.push(Math.floor(Math.random() * 10));
  const sum = digits.reduce((s, d, i) => s + (i % 2 ? d : (d * 2 > 9 ? d * 2 - 9 : d * 2)), 0);
  return digits.join('') + (10 - sum % 10) % 10;
}

export default function (shop) {
  const idempotencyKey = `${__VU}-${__ITER}-${Date.now()}`;
  const order = { method: 'POST', url: BASE.replace('://', `://${shop.keyId}:${shop.keySecret}@`) + '/v1/orders',
    body: JSON.stringify({ amount: 100 + Math.floor(Math.random() * 500000), currency: 'INR' }),
    params: { headers: { ...json, 'Idempotency-Key': idempotencyKey }, tags: { name: '/v1/orders' }, responseCallback: http.expectedStatuses(200, 201, 409) } };
  const ids = http.batch([order, order]).filter(r => r.status < 300).map(r => r.json('id'));
  if (!check(ids, { 'order created': i => i.length > 0 })) return;
  if (new Set(ids).size > 1) twoOrders.add(1);

  const session = post('/checkout/api/session', { order_id: ids[0], key_id: shop.keyId });
  if (!check(session, { 'session opened': r => r.status === 200 })) return;
  const pay = post('/checkout/api/pay/card', { number: randomCard(), exp_month: 12, exp_year: 30, cvv: '123' }, { Authorization: 'Bearer ' + session.json('token') });
  if (!check(pay, { 'payment answered': r => r.status === 200 })) return;
  const state = pay.json('state');
  if (state === 'PROCESSING') unsure.add(1);
  else { payTime.add(pay.timings.duration); paid.add(state === 'SUCCESS'); }
}
