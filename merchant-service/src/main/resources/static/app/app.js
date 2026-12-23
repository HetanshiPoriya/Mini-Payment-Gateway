'use strict';
const $ = id => document.getElementById(id);
let session = null; // the access token lives in memory only

/** Builds an element. Text always goes in as text, never as HTML. */
function h(tag, props, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k === 'class') el.className = v;
    else if (v !== null && v !== undefined && v !== false) el.setAttribute(k, v === true ? '' : v);
  }
  el.append(...children.flat(Infinity).filter(c => c !== null && c !== undefined));
  return el;
}

const money = paise => paise === null || paise === undefined ? '' :
  new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' }).format(paise / 100);
const when = t => t ? new Date(typeof t === 'number' ? t * 1000 : t).toLocaleString('en-IN', { dateStyle: 'medium', timeStyle: 'short' }) : '';
const GOOD = ['PAID', 'CAPTURED', 'PROCESSED', 'DELIVERED', 'APPROVED', 'ACTIVE'];
const BAD = ['FAILED', 'REJECTED', 'REVOKED'];
const WAIT = ['PENDING', 'RETRYING', 'PROCESSING', 'EXPIRING'];
function status(s) {
  const text = s.charAt(0) + s.slice(1).toLowerCase().replaceAll('_', ' ');
  return h('span', { class: GOOD.includes(s) ? 'ok' : BAD.includes(s) ? 'bad' : WAIT.includes(s) ? 'wait' : '' }, text);
}
const id = text => h('span', { class: 'id' }, text);
const num = text => ({ num: true, text });

function table(headers, rows, empty) {
  if (!rows.length) return h('div', { class: 'scroll' }, h('p', { class: 'empty' }, empty));
  return h('div', { class: 'scroll' }, h('table', {},
    h('thead', {}, h('tr', {}, headers.map((t, i) => h('th', { scope: 'col', class: rows[0][i]?.num ? 'num' : null }, t)))),
    h('tbody', {}, rows.map(r => h('tr', {}, r.map(c => c?.num ? h('td', { class: 'num' }, c.text) : h('td', {}, c ?? '')))))));
}
const facts = pairs => h('dl', { class: 'facts' }, pairs.map(([k, v]) => [h('dt', {}, k), h('dd', {}, v ?? '')]));
const figures = pairs => h('dl', { class: 'figures' }, pairs.map(([k, v]) => h('div', {}, h('dt', {}, k), h('dd', {}, v))));

function toast(message) {
  $('toast').textContent = message;
  $('toast').hidden = false;
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => { $('toast').hidden = true; }, 5000);
}

async function request(method, path, body, extra) {
  const headers = { ...extra };
  if (session) headers.Authorization = 'Bearer ' + session.access_token;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  return fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
}

let refreshing = null;
/** Several calls may expire together; they must share one refresh, because a refresh token works once. */
function refresh() {
  refreshing ??= (async () => {
    const response = await fetch('/dashboard/auth/refresh', { method: 'POST' });
    session = response.ok ? await response.json() : null;
    return response.ok;
  })().finally(() => { refreshing = null; });
  return refreshing;
}

async function api(method, path, body, extra) {
  let response = await request(method, path, body, extra);
  if (response.status === 401 && await refresh()) response = await request(method, path, body, extra);
  if (response.status === 401) { showLogin(); throw new Error('Please log in again'); }
  const data = await response.json().catch(() => null);
  if (!response.ok) throw new Error(data?.error?.description || 'Something went wrong. Please try again.');
  return data;
}

/** A button that runs something, shows errors, then reloads the page. */
function action(label, run, quiet) {
  return h('button', { type: 'button', class: quiet ? 'quiet' : null, onclick: async e => {
    e.target.disabled = true;
    try { if (await run() !== false) await render(); } catch (error) { toast(error.message); } finally { e.target.disabled = false; }
  } }, label);
}

const field = (name, label, props) => h('div', {}, h('label', { for: name }, label), h('input', { id: name, ...props }));
const today = offset => new Date(Date.now() + 5.5 * 3600e3 + (offset || 0) * 86400e3).toISOString().slice(0, 10);

let newSecret = null;
const pages = {
  overview: { title: 'Overview', async load() {
    const [s, b] = await Promise.all([api('GET', '/dashboard/stats'), api('GET', '/dashboard/balance')]);
    return [
      figures([['Collected today', money(s.volume)], ['Payments today', s.payment_count],
        ['Success rate', s.success_rate === null ? 'None yet' : (s.success_rate * 100).toFixed(1) + '%'],
        ['Pending', s.pending], ['Balance owed to you', money(b.balance)]]),
      h('h2', {}, 'By method'),
      table(['Method', 'Attempts', 'Succeeded', 'Failed'], s.by_method.map(m => [m.method === 'UPI' ? 'UPI' : 'Card', num(m.total), num(m.succeeded), num(m.failed)]), 'No payments today.'),
      h('h2', {}, 'Why payments failed'),
      table(['Reason', 'Count'], s.failures.map(f => [f.error_code.toLowerCase().replaceAll('_', ' '), num(f.count)]), 'No failed payments today.')];
  } },
  payments: { title: 'Payments', async load(arg) {
    if (arg) return paymentDetail(arg);
    const chosen = pages.payments.status || '';
    const list = await api('GET', '/dashboard/payments?limit=50' + (chosen ? '&status=' + chosen : '') + (pages.payments.cursor ? '&cursor=' + pages.payments.cursor : ''));
    const select = h('select', { id: 'status', onchange: e => { pages.payments.status = e.target.value; pages.payments.cursor = null; render(); } },
      ['', 'CAPTURED', 'PENDING', 'AUTHORIZED', 'FAILED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'VOIDED'].map(s => h('option', { value: s, selected: s === chosen }, s ? s.charAt(0) + s.slice(1).toLowerCase().replaceAll('_', ' ') : 'All')));
    const search = h('form', { class: 'bar', onsubmit: e => { e.preventDefault(); location.hash = '#payments/' + $('find').value.trim(); } },
      h('div', {}, h('label', { for: 'status' }, 'Status'), select), field('find', 'Payment ID', { placeholder: 'pay_...', required: true }), h('button', { class: 'quiet' }, 'Open'));
    return [search, table(['Payment', 'Amount', 'Status', 'Paid with', 'Created'], list.items.map(p => [
      h('a', { href: '#payments/' + p.id }, id(p.id)), num(money(p.amount)), status(p.status), paidWith(p), when(p.created_at)]), 'No payments match.'),
      list.next_cursor ? h('p', {}, action('Older payments', () => { pages.payments.cursor = list.next_cursor; }, true)) : null];
  } },
  orders: { title: 'Orders', async load(arg) {
    if (arg) {
      const [o, attempts] = await Promise.all([api('GET', '/dashboard/orders/' + encodeURIComponent(arg)), api('GET', '/dashboard/orders/' + encodeURIComponent(arg) + '/payments')]);
      return [facts([['Order', id(o.id)], ['Status', status(o.status)], ['Amount', money(o.amount)], ['Receipt', o.receipt], ['Created', when(o.created_at)]]),
        h('h2', {}, 'Payment attempts'), table(['Payment', 'Status', 'Paid with', 'Reason', 'Created'], attempts.map(p => [h('a', { href: '#payments/' + p.id }, id(p.id)), status(p.status), paidWith(p), p.error_message, when(p.created_at)]), 'Nobody has tried to pay this order yet.')];
    }
    const list = await api('GET', '/dashboard/orders?limit=50');
    return [table(['Order', 'Amount', 'Status', 'Attempts', 'Receipt', 'Created'], list.items.map(o => [h('a', { href: '#orders/' + o.id }, id(o.id)), num(money(o.amount)), status(o.status), num(o.attempts), o.receipt, when(o.created_at)]), 'No orders yet. Create one through the API.')];
  } },
  refunds: { title: 'Refunds', async load() {
    const list = await api('GET', '/dashboard/refunds?limit=50');
    return [table(['Refund', 'Payment', 'Amount', 'Status', 'Reason', 'Created'], list.items.map(r => [id(r.id), h('a', { href: '#payments/' + r.payment_id }, id(r.payment_id)), num(money(r.amount)), status(r.status), r.reason, when(r.created_at)]), 'No refunds yet. Open a payment to refund it.')];
  } },
  settlements: { title: 'Settlements', async load(arg) {
    if (arg) {
      const { settlement: s, items } = await api('GET', '/dashboard/settlements/' + encodeURIComponent(arg));
      return [facts([['Settlement', id(s.id)], ['For', s.for_date], ['Status', status(s.status)], ['Collected', money(s.gross)], ['Refunds', money(s.refunds)], ['Fees', money(s.fees)], ['GST on fees', money(s.gst)], ['Owed from before', money(s.carry_forward)], ['Paid to you', money(Math.max(0, s.net))], ['Bank reference (UTR)', s.utr], ['Problem', s.failure_reason]].filter(([, v]) => v)),
        h('h2', {}, 'What it covers'), table(['Type', 'ID', 'Amount', 'Fee', 'GST'], items.map(i => [i.item_type === 'PAYMENT' ? 'Payment' : 'Refund', id(i.item_id), num(money(i.amount)), num(money(i.fee)), num(money(i.gst))]), 'Nothing.')];
    }
    const list = await api('GET', '/dashboard/settlements');
    return [table(['Date', 'Settlement', 'Collected', 'Refunds', 'Fees', 'GST', 'Net', 'Status', 'UTR'], list.map(s => [s.for_date, h('a', { href: '#settlements/' + s.id }, id(s.id)), num(money(s.gross)), num(money(s.refunds)), num(money(s.fees)), num(money(s.gst)), num(money(s.net)), status(s.status), s.utr]), 'No settlements yet. Each day is settled at 2 am the next morning.')];
  } },
  webhooks: { title: 'Webhooks', async load() {
    const [endpoints, deliveries] = await Promise.all([api('GET', '/dashboard/webhooks'), api('GET', '/dashboard/webhooks/deliveries')]);
    return [h('form', { class: 'bar', onsubmit: async e => { e.preventDefault(); try { await api('POST', '/dashboard/webhooks', { url: $('url').value }); await render(); } catch (error) { toast(error.message); } } },
      field('url', 'New endpoint URL', { type: 'url', required: true, placeholder: 'https://example.com/webhooks', size: 40 }), h('button', {}, 'Add endpoint')),
      table(['URL', 'Events', 'Signing secret', ''], endpoints.map(e => [e.url, e.events.length + ' types', h('details', {}, h('summary', {}, 'Show'), id(e.secret)), action('Remove', () => api('DELETE', '/dashboard/webhooks/' + e.id), true)]), 'No endpoints yet.'),
      h('h2', {}, 'Recent deliveries'),
      table(['Event', 'Type', 'Status', 'Attempts', 'Last result', 'Next try', ''], deliveries.map(d => [id(d.event_id), d.type, status(d.status), num(d.attempts), d.last_error || (d.last_status_code ? 'HTTP ' + d.last_status_code : ''), d.status === 'RETRYING' ? when(d.next_attempt_at) : '', action('Redeliver', () => api('POST', '/dashboard/webhooks/deliveries/' + d.id + '/redeliver'), true)]), 'Nothing sent yet.')];
  } },
  keys: { title: 'API keys', async load() {
    const list = await api('GET', '/dashboard/api-keys');
    const shown = newSecret; newSecret = null;
    return [shown ? h('div', { class: 'notice' }, h('p', {}, 'Copy this secret now. It cannot be shown again.'), facts([['Key ID', id(shown.key_id)], ['Key secret', id(shown.key_secret)]])) : null,
      h('p', {}, action('Create key', async () => { newSecret = await api('POST', '/dashboard/api-keys'); })),
      table(['Key ID', 'Status', 'Created', 'Last used', 'Stops working', ''], list.map(k => [id(k.key_id), status(k.status), when(k.created_at), when(k.last_used_at), when(k.expires_at),
        k.status === 'REVOKED' ? '' : h('span', {}, k.status === 'ACTIVE' ? action('Rotate', async () => { newSecret = await api('POST', '/dashboard/api-keys/' + k.key_id + '/rotate'); }, true) : null, ' ',
          action('Revoke', () => confirm('Revoke ' + k.key_id + '? Anything using it stops working at once.') && api('POST', '/dashboard/api-keys/' + k.key_id + '/revoke'), true))]), 'No keys yet.')];
  } },
  settings: { title: 'Settings', async load() {
    const [p, s] = await Promise.all([api('GET', '/dashboard/profile'), api('GET', '/dashboard/signing-secret')]);
    return [facts([['Business', p.business_name], ['Email', p.email], ['KYC', status(p.kyc_status)], ['Plan', p.plan_name + ': cards ' + p.card_fee_bps / 100 + '%, UPI ' + p.upi_fee_bps / 100 + '%, plus ' + p.gst_bps / 100 + '% GST on the fee'],
      ['Bank account', p.settlement_last4 ? 'Ends in ' + p.settlement_last4 + ', ' + p.settlement_ifsc : 'Not set. Settlements cannot be paid until you add one.'],
      ['Signing secret', h('details', {}, h('summary', {}, 'Show'), id(s.signing_secret))]]),
      h('h2', {}, 'Settlement bank account'), h('form', { class: 'bar', onsubmit: async e => { e.preventDefault(); try { await api('PUT', '/dashboard/profile/bank-account', { account: $('account').value, ifsc: $('ifsc').value.toUpperCase() }); toast('Bank account saved'); await render(); } catch (error) { toast(error.message); } } },
        field('account', 'Test account number', { required: true, inputmode: 'numeric', pattern: '\\d{9,18}', placeholder: '000111222333', autocomplete: 'off' }), field('ifsc', 'IFSC', { required: true, maxlength: 11, placeholder: 'MOCK0000001', autocomplete: 'off' }), h('button', {}, 'Save'))];
  } },
  recon: { title: 'Reconciliation', admin: true, async load(arg) {
    const runs = await api('GET', '/admin/recon');
    const date = arg || runs[0]?.for_date;
    const report = date && runs.some(r => r.for_date === date) ? await api('GET', '/admin/recon/' + date) : null;
    const critical = report ? report.run.missing_at_bank + report.run.missing_at_tinypay + report.run.amount_mismatch + report.run.status_mismatch : 0;
    return [h('div', { class: 'bar' }, field('day', 'Date', { type: 'date', value: today() }),
      action('Settle this day', async () => { const r = await api('POST', '/admin/settlements/run?date=' + $('day').value); toast('Settlement ' + r.status.toLowerCase()); return false; }),
      action('Reconcile this day', async () => { const day = $('day').value; await api('POST', '/admin/recon/run?date=' + day); location.hash = '#recon/' + day; })),
      report ? [critical ? h('p', { class: 'notice alarm', role: 'alert' }, critical + ' transactions on ' + date + ' do not match the bank and need checking.') : null,
        h('h2', {}, 'Report for ' + date), figures([['Matched', report.run.matched], ['Matched amount', money(report.run.matched_amount)], ['Fixed automatically', report.run.auto_resolved], ['Need checking', critical]]),
        h('h2', {}, 'Exceptions'), table(['Kind', 'Type', 'Reference', 'Our amount', 'Bank amount', 'Our status', 'Bank status'], report.exceptions.map(i => [i.category.charAt(0) + i.category.slice(1).toLowerCase().replaceAll('_', ' '), i.type.toLowerCase(), id(i.reference), num(money(i.our_amount)), num(money(i.bank_amount)), i.our_status || 'none', i.bank_status || 'none']), 'Everything matches.')] : null,
      h('h2', {}, 'Earlier runs'), table(['Date', 'Run at', 'Matched', 'Auto resolved'], runs.map(r => [h('a', { href: '#recon/' + r.for_date }, r.for_date), when(r.created_at), num(r.matched), num(r.auto_resolved)]), 'No runs yet. Reconciliation runs at 3 am every day.')].flat();
  } },
  merchants: { title: 'Merchants', admin: true, async load() {
    const [list, inv] = await Promise.all([api('GET', '/admin/merchants'), api('GET', '/admin/ledger/invariants')]);
    return [inv.ok ? h('p', {}, 'Ledger check: ', h('span', { class: 'ok' }, 'balanced')) : h('p', { class: 'notice alarm', role: 'alert' }, 'The ledger does not balance. ' + inv.violations.length + ' problems found.'),
      table(['Business', 'Email', 'KYC', 'Plan', 'Largest payment', ''], list.map(m => [m.business_name, m.email, status(m.kyc_status), m.plan_name, num(money(m.max_txn_paise)),
        m.role === 'ADMIN' ? '' : m.kyc_status === 'APPROVED' ? action('Reject KYC', () => api('PUT', '/admin/merchants/' + m.id, { kyc_status: 'REJECTED' }), true) : action('Approve KYC', () => api('PUT', '/admin/merchants/' + m.id, { kyc_status: 'APPROVED' }), true)]), 'No merchants.')];
  } },
};

const paidWith = p => p.card ? 'Card ending ' + p.card.last4 : p.vpa;

async function paymentDetail(paymentId) {
  const d = await api('GET', '/dashboard/payments/' + encodeURIComponent(paymentId) + '/detail');
  const p = d.payment;
  const left = ['CAPTURED', 'PARTIALLY_REFUNDED'].includes(p.status) ? p.amount - p.amount_refunded : 0;
  const key = crypto.randomUUID(); // one key per form: pressing the button twice cannot refund twice
  const refund = left ? h('form', { class: 'bar', onsubmit: async e => {
    e.preventDefault();
    const amount = Math.round(Number($('refund').value) * 100);
    try { await api('POST', '/dashboard/payments/' + p.id + '/refunds', { amount, reason: $('reason').value || null }, { 'Idempotency-Key': key }); toast('Refund of ' + money(amount) + ' started'); } catch (error) { toast(error.message); }
    await render();
  } }, field('refund', 'Refund amount (₹)', { type: 'number', step: '0.01', min: '0.01', max: left / 100, value: left / 100, required: true }), field('reason', 'Reason (optional)', { maxlength: 255 }), h('button', {}, 'Refund')) : null;
  const move = verb => action(verb === 'capture' ? 'Capture' : 'Release hold', () => api('POST', '/dashboard/payments/' + p.id + '/' + verb, undefined, { 'Idempotency-Key': verb + '-' + p.id }), verb !== 'capture');
  return [facts([['Payment', id(p.id)], ['Order', h('a', { href: '#orders/' + p.order_id }, id(p.order_id))], ['Status', status(p.status)], ['Amount', money(p.amount)], ['Paid with', paidWith(p)], ['Fee and GST', p.fee === null ? '' : money(p.fee) + ' + ' + money(p.gst)], ['Refunded', p.amount_refunded ? money(p.amount_refunded) : ''], ['Problem', p.error_message], ['Risk score', d.risk_score === null ? '' : d.risk_score + (d.risk_reasons?.length ? ': ' + d.risk_reasons.join(', ') : '')], ['Bank reference', id(d.bank_reference)]].filter(([, v]) => v !== '' && v !== null)),
    p.status === 'AUTHORIZED' ? h('p', { class: 'bar' }, move('capture'), move('void')) : null,
    left ? h('h2', {}, 'Refund') : null, refund,
    h('h2', {}, 'Timeline'), table(['When', 'Change', 'Detail', 'Caused by'], d.timeline.map(t => [when(t.created_at), status(t.to_status), t.reason, t.actor.toLowerCase().replaceAll('_', ' ')]), 'Nothing yet.'),
    d.refunds.length ? h('h2', {}, 'Refunds') : null, d.refunds.length ? table(['Refund', 'Amount', 'Status', 'Created'], d.refunds.map(r => [id(r.id), num(money(r.amount)), status(r.status), when(r.created_at)]), '') : null];
}

let turn = 0;
async function render() {
  const [name, arg] = (location.hash.slice(1) || 'overview').split('/');
  const page = pages[name] && (!pages[name].admin || session?.role === 'ADMIN') ? pages[name] : pages.overview;
  const mine = ++turn;
  $('links').replaceChildren(...Object.entries(pages).filter(([, p]) => !p.admin || session.role === 'ADMIN').map(([key, p]) => h('a', { href: '#' + key, 'aria-current': p === page ? 'page' : null }, p.title)));
  document.title = page.title + ', TinyPay';
  let content;
  try { content = await page.load(arg); } catch (e) { content = [h('p', { class: 'notice alarm', role: 'alert' }, e.message)]; }
  if (mine === turn && session) $('view').replaceChildren(h('h1', {}, page.title), ...content.flat().filter(Boolean));
}

function showLogin() {
  session = null;
  $('shell').hidden = true;
  $('login').hidden = false;
}
function showShell() {
  $('login').hidden = true;
  $('shell').hidden = false;
  return render();
}

let signingUp = false;
$('switch').addEventListener('click', () => {
  signingUp = !signingUp;
  $('signup-only').hidden = !signingUp;
  $('business').required = signingUp;
  $('login-button').textContent = signingUp ? 'Create account' : 'Log in';
  $('switch').textContent = signingUp ? 'I already have an account' : 'Create an account';
});
$('login-form').addEventListener('submit', async e => {
  e.preventDefault();
  $('login-error').hidden = true;
  const body = { email: $('email').value, password: $('password').value };
  if (signingUp) body.business_name = $('business').value;
  const response = await request('POST', '/dashboard/auth/' + (signingUp ? 'signup' : 'login'), body);
  const data = await response.json().catch(() => null);
  if (!response.ok) {
    $('login-error').textContent = data?.error?.description || 'Could not log in. Please try again.';
    $('login-error').hidden = false;
    return;
  }
  session = data;
  $('password').value = '';
  await showShell();
});
$('logout').addEventListener('click', async () => { await request('POST', '/dashboard/auth/logout'); showLogin(); });
window.addEventListener('hashchange', () => { pages.payments.cursor = null; if (session) render(); });
(async () => { if (await refresh()) await showShell(); else showLogin(); })();
