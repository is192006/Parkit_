// Admin booking details (F4). Existing ADMIN endpoints:
//   GET  /api/admin/bookings/{ref}                 -> AdminBookingResponse
//   GET  /api/admin/bookings/{ref}/payments        -> PaymentResponse[]
//   GET  /api/admin/bookings/{ref}/refunds         -> RefundResponse[]
//   POST /api/admin/bookings/{ref}/counter-payment Idempotency-Key, {simulatedOutcome} (BR-23; 410 hold expired)
//   POST /api/admin/bookings/{ref}/cancel {reason, simulatedRefundOutcome} (BR-14: paid -> full refund)
//   POST /api/admin/refunds/{id}/retry {simulatedRefundOutcome}
// Check-in, check-out and overstay collection belong to the arrival desk (F5).
import { api, ApiError, idempotencyKey } from '../api.js';
import { bootPortal } from '../shell.js';
import { el, icon, statusBadge, toast, renderRows, emptyState, errorState } from '../ui.js';
import { money, dateTime, dateTimeRange, enumLabel, countdown } from '../format.js';
import { priceLines, refParam } from '../booking-common.js';
import { TYPE_LABEL, adminUrls, detailList, backLink, field, input, formModal, outcomeField } from '../admin-common.js';

const root = document.querySelector('[data-page-root]');
const actions = document.querySelector('[data-page-actions]');
const heading = document.querySelector('h1');
const ref = refParam();
let timer = null;

await bootPortal();

function table(caption, headers, columns, rows, empty) {
  const tb = el('tbody');
  renderRows(tb, columns, rows, { empty });
  return el('div', { class: 'table-responsive' }, el('table', { class: 'table table-stack' },
    el('caption', { class: 'visually-hidden' }, caption),
    el('thead', {}, el('tr', {}, headers.map((h) => el('th', { scope: 'col' }, h)))), tb));
}

/** A FAILED refund can be retried when it is its payment's latest refund and nothing is PENDING/SUCCESS. */
function retryable(refund, refunds) {
  if (refund.status !== 'FAILED') return false;
  const same = refunds.filter((r) => r.paymentId === refund.paymentId);
  return !same.some((r) => r.status === 'PENDING' || r.status === 'SUCCESS') && Math.max(...same.map((r) => r.refundId)) === refund.refundId;
}

function render(a, payments, refunds) {
  const b = a.booking;
  heading.textContent = 'Booking ';
  heading.append(el('code', { class: 'fs-5' }, b.reference));
  document.title = `Booking ${b.reference} · ParkIt`;

  const holdOpen = b.status === 'PENDING_PAYMENT' && b.holdExpiresAt && new Date(b.holdExpiresAt).getTime() > Date.now();
  const cancellable = b.status === 'PENDING_PAYMENT' || b.status === 'CONFIRMED';
  actions.replaceChildren(...[
    holdOpen ? el('button', { type: 'button', class: 'btn btn-accent', dataset: { action: 'counter-payment' }, onclick: () => counterPayment(b) },
      icon('cash-coin'), 'Record counter payment') : null,
    cancellable ? el('button', { type: 'button', class: 'btn btn-outline-danger', dataset: { action: 'cancel-booking' }, onclick: () => cancelBooking(b) },
      icon('x-circle'), 'Cancel booking') : null,
  ].filter(Boolean)); // replaceChildren would print a null as text

  const holdBanner = holdOpen ? (() => {
    const left = el('strong', { role: 'timer', 'aria-live': 'off' });
    const expires = new Date(b.holdExpiresAt).getTime();
    const tick = () => {
      const ms = expires - Date.now();
      left.textContent = countdown(ms);
      if (ms <= 0) { clearInterval(timer); timer = null; setTimeout(load, 1500); }
    };
    tick();
    timer = setInterval(tick, 1000);
    return el('div', { class: 'alert alert-warning d-flex flex-wrap align-items-center gap-2', role: 'status', dataset: { hold: '' } },
      icon('hourglass-split'), el('span', { class: 'flex-grow-1' }, 'Awaiting payment. The slot is held for '), left);
  })() : null;

  const bookingCard = el('div', { class: 'card h-100' },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Booking'), statusBadge(b.status)),
    el('div', { class: 'card-body' }, detailList([
      ['Scheduled', dateTimeRange(b.startTime, b.endTime)],
      ['Vehicle', el('span', {}, el('span', { class: 'vehicle-plate' }, b.registrationNumber), ' ', TYPE_LABEL[b.vehicleType] || '')],
      ['Slot', b.slotNumber || 'Not allocated'],
      ['Created', `${dateTime(b.createdAt)}${a.createdByUserId && a.createdByUserId !== a.customerId ? ' · at the counter' : ''}`],
      b.confirmedAt ? ['Confirmed', dateTime(b.confirmedAt)] : null,
      b.actualCheckIn ? ['Checked in', dateTime(b.actualCheckIn)] : null,
      b.actualCheckOut ? ['Checked out', dateTime(b.actualCheckOut)] : null,
      a.reassignmentWaitUntil ? ['Reassignment wait', `until ${dateTime(a.reassignmentWaitUntil)}${a.waitResolvedAt ? ` · resolved ${dateTime(a.waitResolvedAt)}` : ''}`] : null,
      Number(b.overstayAmount) > 0 ? ['Overstay', `${b.overstayMinutes} min · ${money(b.overstayAmount)} · ${enumLabel(b.overstayPaymentStatus)}`] : null,
      b.cancelledAt ? ['Cancelled', `${dateTime(b.cancelledAt)}${b.cancellationReason ? ` · ${b.cancellationReason}` : ''}`] : null,
    ])));

  const customerCard = el('div', { class: 'card mb-3' },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Customer')),
    el('div', { class: 'card-body' },
      el('div', { class: 'fw-medium', dataset: { customerName: '' } }, a.customerName),
      el('div', { class: 'text-muted small mb-2' }, a.customerEmail),
      el('div', { class: 'd-flex flex-wrap gap-3 small' },
        el('a', { href: adminUrls.customer(a.customerEmail) }, 'Customer profile'),
        el('a', { href: adminUrls.bookings({ customerId: a.customerId, customer: a.customerName }) }, 'All bookings'))));
  const priceCard = el('div', { class: 'card' },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Price')),
    el('div', { class: 'card-body' }, priceLines(b.price)));

  const paymentsCard = el('div', { class: 'card table-card mb-4', dataset: { section: 'payments' } },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Payments')),
    table('Payments for this booking', ['Type', 'Method', 'Amount', 'Status', 'Reference', 'Time'], [
      { label: 'Type', render: (p) => enumLabel(p.paymentType) },
      { label: 'Method', render: (p) => enumLabel(p.paymentMethod) },
      { label: 'Amount', render: (p) => el('span', { class: 'tabular' }, money(p.amount)) },
      { label: 'Status', render: (p) => el('span', {}, statusBadge(p.status), p.failureReason ? el('div', { class: 'text-muted small mt-1' }, p.failureReason) : null) },
      { label: 'Reference', render: (p) => (p.transactionReference ? el('code', {}, p.transactionReference) : '—') },
      { label: 'Time', render: (p) => dateTime(p.completedAt || p.createdAt) },
    ], payments, emptyState({ icon: 'credit-card', title: 'No payments yet' })));

  const refundsCard = el('div', { class: 'card table-card', dataset: { section: 'refunds' } },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Refunds')),
    table('Refunds for this booking', ['Amount', 'Status', 'Reason', 'Reference', 'Time', 'Actions'], [
      { label: 'Amount', render: (r) => el('span', { class: 'tabular' }, money(r.amount)) },
      { label: 'Status', render: (r) => el('span', { dataset: { refundStatus: r.status } }, statusBadge(r.status), r.failureReason ? el('div', { class: 'text-muted small mt-1' }, r.failureReason) : null) },
      { label: 'Reason', render: (r) => r.reason },
      { label: 'Reference', render: (r) => (r.refundReference ? el('code', {}, r.refundReference) : '—') },
      { label: 'Time', render: (r) => dateTime(r.completedAt || r.createdAt) },
      {
        label: 'Actions',
        render: (r) => (retryable(r, refunds)
          ? el('button', { type: 'button', class: 'btn btn-outline-primary btn-sm', dataset: { retryRefund: r.refundId }, onclick: () => retryRefund(r) }, icon('arrow-clockwise'), 'Retry')
          : el('span', { class: 'text-muted small' }, '—')),
      },
    ], refunds, emptyState({ icon: 'arrow-counterclockwise', title: 'No refunds' })));

  root.replaceChildren(
    backLink(adminUrls.bookings(), 'All bookings'),
    holdBanner || '',
    el('div', { class: 'row g-3 mb-4' },
      el('div', { class: 'col-lg-7' }, bookingCard),
      el('div', { class: 'col-lg-5' }, customerCard, priceCard)),
    paymentsCard,
    refundsCard);
}

async function load() {
  if (timer) { clearInterval(timer); timer = null; }
  root.setAttribute('aria-busy', 'true');
  if (!ref) {
    root.replaceChildren(el('div', { class: 'card' }, emptyState({ icon: 'journal-x', title: 'No booking selected', headingLevel: 2,
      action: el('a', { class: 'btn btn-primary btn-sm', href: adminUrls.bookings() }, 'Go to bookings') })));
    root.setAttribute('aria-busy', 'false');
    return;
  }
  try {
    const enc = encodeURIComponent(ref);
    const [a, payments, refunds] = await Promise.all([
      api.get(`/api/admin/bookings/${enc}`), api.get(`/api/admin/bookings/${enc}/payments`), api.get(`/api/admin/bookings/${enc}/refunds`),
    ]);
    render(a, payments, refunds);
  } catch (err) {
    const notFound = err instanceof ApiError && err.status === 404;
    root.replaceChildren(backLink(adminUrls.bookings(), 'All bookings'), el('div', { class: 'card' }, notFound
      ? emptyState({ icon: 'journal-x', title: 'Booking not found', text: 'Check the reference and try again.', headingLevel: 2 })
      : errorState(err, load)));
  } finally {
    root.setAttribute('aria-busy', 'false');
  }
}

// ------------------------------------------------------------------ actions
async function counterPayment(b) {
  const key = idempotencyKey(); // one key per dialog: a double submit replays instead of paying twice
  const payment = await formModal({
    title: 'Record counter payment',
    submitText: `Record ${money(b.price?.total)}`,
    intro: `The customer pays ${money(b.price?.total)} at the counter for ${b.registrationNumber}.`,
    fields: [outcomeField('simulatedOutcome', 'Simulated payment result')],
    onSubmit: (v) => api.post(`/api/admin/bookings/${encodeURIComponent(b.reference)}/counter-payment`,
      { simulatedOutcome: v.simulatedOutcome }, { headers: { 'Idempotency-Key': key } }),
  });
  if (payment) {
    toast(payment.status === 'SUCCESS' ? 'Payment recorded. The booking is confirmed.' : 'The payment failed. The hold stays open until it expires.',
      { tone: payment.status === 'SUCCESS' ? 'success' : 'warning' });
    load();
  }
}

async function cancelBooking(b) {
  const paid = b.status === 'CONFIRMED';
  const result = await formModal({
    title: 'Cancel booking',
    submitText: 'Cancel booking',
    danger: true,
    intro: paid ? `The booking is paid; the customer receives a full refund of ${money(b.price?.total)} (BR-14).`
      : 'The payment hold is released. Nothing has been paid.',
    fields: [
      field('Reason', input('reason', { maxlength: 255, required: true, placeholder: 'e.g. Customer request at the counter' })),
      paid ? outcomeField('simulatedRefundOutcome', 'Simulated refund result') : null,
    ],
    validate: (v) => (v.reason ? {} : { reason: 'A reason is required.' }),
    onSubmit: (v) => api.post(`/api/admin/bookings/${encodeURIComponent(b.reference)}/cancel`,
      { reason: v.reason, simulatedRefundOutcome: paid ? v.simulatedRefundOutcome : null }),
  });
  if (result) {
    const refund = result.refund;
    toast(!refund ? 'Booking cancelled.' : refund.status === 'SUCCESS' ? 'Booking cancelled and refunded.'
      : 'Booking cancelled, but the refund failed. Retry it from the refunds list.', { tone: !refund || refund.status === 'SUCCESS' ? 'success' : 'warning' });
    load();
  }
}

async function retryRefund(refund) {
  const result = await formModal({
    title: 'Retry refund',
    submitText: 'Retry refund',
    intro: `Retries the full refund of ${money(refund.amount)} as a new refund record.`,
    fields: [outcomeField('simulatedRefundOutcome', 'Simulated refund result')],
    onSubmit: (v) => api.post(`/api/admin/refunds/${refund.refundId}/retry`, { simulatedRefundOutcome: v.simulatedRefundOutcome }),
  });
  if (result) {
    toast(result.status === 'SUCCESS' ? 'Refund succeeded.' : 'The refund failed again.', { tone: result.status === 'SUCCESS' ? 'success' : 'warning' });
    load();
  }
}

load();
