'use strict';
const $ = id => document.getElementById(id);
const params = new URLSearchParams(location.search);
let token;

async function api(path, body) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = 'Bearer ' + token;
  const response = await fetch('/checkout/api' + path, body
    ? { method: 'POST', headers, body: JSON.stringify(body) } : { headers });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) {
    const error = new Error(data.error?.description || 'Something went wrong. Please try again.');
    error.reason = data.error?.reason;
    throw error;
  }
  return data;
}

function showError(message) {
  $('error').textContent = message;
  $('error').hidden = !message;
}

function outcome(kind, title, text, paymentId) {
  $('pay').hidden = true;
  $('outcome').hidden = false;
  $('mark').className = kind;
  $('outcome-title').textContent = title;
  $('outcome-text').textContent = text;
  $('payment-id').textContent = paymentId ? 'Payment ' + paymentId : '';
}

function showForm(message) {
  $('outcome').hidden = true;
  $('pay').hidden = false;
  showError(message || '');
}

function handle(result, method) {
  if (result.state === 'SUCCESS') {
    outcome('done', 'Payment successful', result.redirect_url ? 'Taking you back to the shop.' : 'You can close this page.', result.payment_id);
    if (result.redirect_url) {
      $('continue').href = result.redirect_url;
      $('continue').hidden = false;
      setTimeout(() => location.assign(result.redirect_url), 1500);
    }
  } else if (result.state === 'FAILED') {
    showForm((result.message || 'The payment failed') + '. You have not been charged. You can try again.');
  } else {
    if (method === 'upi') {
      outcome('waiting', 'Approve the request in your UPI app', 'This page updates once you respond. The request expires in 5 minutes.', result.payment_id);
    } else {
      outcome('waiting', 'Confirming your payment', 'The bank is taking longer than usual. Please do not pay again.', result.payment_id);
    }
    setTimeout(() => poll(result.payment_id, method), 3000);
  }
}

async function poll(paymentId, method) {
  try {
    handle(await api('/payments/' + paymentId + '/status'), method);
  } catch (e) {
    if (e.reason === 'checkout_expired') {
      outcome('stopped', 'We are still confirming', 'Please do not pay again. The shop will be told as soon as the bank answers.', paymentId);
    } else {
      setTimeout(() => poll(paymentId, method), 5000);
    }
  }
}

async function submit(form, method, path, body) {
  const button = form.querySelector('.primary');
  button.disabled = true;
  showError('');
  try {
    handle(await api(path, body), method);
  } catch (e) {
    showForm(e.message);
  } finally {
    button.disabled = false;
  }
}

$('card-form').addEventListener('submit', event => {
  event.preventDefault();
  const [month, year] = $('expiry').value.split('/').map(Number);
  submit(event.target, 'card', '/pay/card',
    { number: $('number').value, exp_month: month, exp_year: year, cvv: $('cvv').value });
  $('cvv').value = '';
});

$('upi-form').addEventListener('submit', event => {
  event.preventDefault();
  submit(event.target, 'upi', '/pay/upi', { vpa: $('vpa').value.trim() });
});

for (const [tab, form] of [['tab-card', 'card-form'], ['tab-upi', 'upi-form']]) {
  $(tab).addEventListener('click', () => {
    for (const t of document.querySelectorAll('[role=tab]')) t.setAttribute('aria-selected', String(t.id === tab));
    for (const f of document.querySelectorAll('form')) f.hidden = f.id !== form;
    showError('');
  });
}

$('number').addEventListener('input', e => {
  e.target.value = e.target.value.replace(/\D/g, '').slice(0, 19).replace(/(.{4})(?=.)/g, '$1 ');
});
$('expiry').addEventListener('input', e => {
  const digits = e.target.value.replace(/\D/g, '').slice(0, 4);
  e.target.value = digits.length > 2 ? digits.slice(0, 2) + '/' + digits.slice(2) : digits;
});

(async () => {
  try {
    const session = await api('/session', { order_id: params.get('order_id') || '', key_id: params.get('key_id') || '' });
    token = session.token;
    $('merchant').textContent = session.merchant_name;
    $('amount').textContent = new Intl.NumberFormat('en-IN', { style: 'currency', currency: session.currency }).format(session.amount / 100);
    if (session.current_payment_id) {
      outcome('waiting', 'Checking your payment', 'One moment.', session.current_payment_id);
      poll(session.current_payment_id, 'card');
    } else if (session.status === 'EXPIRED' || session.expires_at * 1000 < Date.now()) {
      outcome('stopped', 'This order has expired', 'Please go back to the shop and start again.');
    } else {
      showForm();
    }
  } catch (e) {
    $('merchant').textContent = 'TinyPay';
    outcome('stopped', 'This checkout link does not work', e.message);
  }
})();
