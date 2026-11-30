// Booking details, cancellation and refund status (F3).
//   GET  /api/bookings/{ref}            -> BookingResponse
//   GET  /api/bookings/{ref}/payments   -> PaymentResponse[] (oldest first)
//   GET  /api/bookings/{ref}/refunds    -> RefundResponse[]
//   POST /api/bookings/{ref}/cancel {reason?} -> CancellationResponse {booking, refund}
//        allowed for CONFIRMED bookings until 2 h before start (exactly 2 h is allowed);
//        422 after the deadline, 409 for an unpaid hold (release it instead).
// Whether Cancel is offered comes from the server's customerCancellable flag and
// cancellationDeadlineLocal; the server re-checks the deadline when cancelling.
import { api, ApiError } from '../api.js';
import { bootPortal } from '../shell.js';
import {
  el, icon, statusBadge, emptyState, errorState, loadingState, confirmDialog, toast, toastError, withButtonLoading,
} from '../ui.js';
import { money, dateTimeRange, dateTime, duration, fromFacilityLocal, enumLabel } from '../format.js';
import { urls, refParam, priceLines, VEHICLE_LABEL } from '../booking-common.js';

const root = document.querySelector('[data-detail]');
const titleEl = document.querySelector('[data-detail-title]');
const subtitleEl = document.querySelector('[data-detail-subtitle]');
const actions = document.querySelector('[data-detail-actions]');
const ref = refParam();

await bootPortal();

const REFUND_TEXT = {
  SUCCESS: 'Refunded in full to your original payment method.',
  PENDING: 'Your refund is being processed.',
  FAILED: 'The refund could not be completed yet. Our team will retry it; you do not need to do anything.',
};

function section(id, title, ...body) {
  return el('section', { class: 'card mb-4', 'aria-labelledby': id },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title', id }, title)),
    ...body);
}

function paymentsTable(payments) {
  if (payments.length === 0) {
    return el('div', { class: 'card-body text-muted small' }, 'No payment attempts yet.');
  }
  return el('div', { class: 'table-responsive' }, el('table', { class: 'table table-stack', dataset: { payments: '' } },
    el('caption', { class: 'visually-hidden' }, 'Payment attempts'),
    el('thead', {}, el('tr', {}, ['Date', 'Type', 'Method', 'Amount', 'Result'].map((h) => el('th', { scope: 'col' }, h)))),
    el('tbody', {}, payments.map((p) => el('tr', {},
      el('td', { 'data-label': 'Date' }, dateTime(p.completedAt || p.createdAt)),
      el('td', { 'data-label': 'Type' }, p.paymentType === 'OVERSTAY' ? 'Overstay' : 'Booking'),
      el('td', { 'data-label': 'Method' }, p.paymentMethod === 'COUNTER_SIMULATED' ? 'At the counter' : 'Online'),
      el('td', { 'data-label': 'Amount', class: 'tabular' }, money(p.amount)),
      el('td', { 'data-label': 'Result' }, el('div', {}, statusBadge(p.status),
        p.failureReason ? el('div', { class: 'small text-muted mt-1' }, p.failureReason) : null,
        p.transactionReference ? el('div', { class: 'small text-muted mt-1' }, el('code', {}, p.transactionReference)) : null)))))));
}

function refundsBlock(refunds) {
  if (refunds.length === 0) return null;
  // Newest first: the latest attempt is the current position.
  const sorted = [...refunds].sort((a, b) => new Date(b.createdAt) - new Date(a.createdAt));
  const current = sorted.find((r) => r.status === 'SUCCESS') || sorted[0];
  return section('refund-h', 'Refund',
    el('div', { class: 'card-body', dataset: { refundStatus: current.status } },
      el('div', { class: 'd-flex align-items-center gap-3 mb-3 flex-wrap' },
        el('span', { class: `stat-icon ${current.status === 'SUCCESS' ? 'accent' : current.status === 'FAILED' ? 'warning' : ''}` },
          icon(current.status === 'SUCCESS' ? 'check-circle' : current.status === 'FAILED' ? 'exclamation-triangle' : 'hourglass-split')),
        el('div', { class: 'flex-grow-1' },
          el('div', { class: 'fw-semibold' }, `${money(current.amount)} refund`),
          el('div', { class: 'text-muted small' }, REFUND_TEXT[current.status] || enumLabel(current.status))),
        statusBadge(current.status)),
      el('dl', { class: 'dl-grid mb-0' },
        el('dt', {}, 'Requested'), el('dd', {}, dateTime(current.createdAt)),
        current.completedAt ? [el('dt', {}, 'Completed'), el('dd', {}, dateTime(current.completedAt))] : null,
        current.refundReference ? [el('dt', {}, 'Refund reference'), el('dd', {}, el('code', {}, current.refundReference))] : null,
        current.reason ? [el('dt', {}, 'Reason'), el('dd', {}, current.reason)] : null),
      sorted.length > 1 ? el('p', { class: 'small text-muted mt-3 mb-0' }, `${sorted.length} refund attempts recorded.`) : null));
}

function cancellationBlock(b) {
  if (b.status !== 'CONFIRMED') return null;
  const deadline = fromFacilityLocal(b.cancellationDeadlineLocal);
  if (b.customerCancellable) {
    return el('p', { class: 'small text-muted mb-0', dataset: { cancelPolicy: 'open' } },
      `You can cancel for a full refund until ${dateTime(deadline)} (2 hours before the start).`);
  }
  return el('div', { class: 'alert alert-warning d-flex gap-2 mb-0', role: 'status', dataset: { cancelPolicy: 'closed' } }, icon('lock'),
    el('div', {}, `Cancellation closed at ${dateTime(deadline)} (2 hours before the start). For changes, please contact the facility.`));
}

async function cancelBooking(b, button) {
  const reason = el('textarea', { class: 'form-control', id: 'cancel-reason', rows: '2', maxlength: '255', placeholder: 'Optional' });
  const body = el('div', {},
    el('p', {}, `Booking ${b.reference} will be cancelled and ${money(b.price?.total)} refunded in full to your original payment method.`),
    el('label', { class: 'form-label', for: 'cancel-reason' }, 'Reason (optional)'),
    reason);
  const ok = await confirmDialog({
    title: 'Cancel this booking?', body, confirmText: 'Cancel booking', cancelText: 'Keep booking', danger: true,
  });
  if (!ok) return;
  try {
    const result = await withButtonLoading(button, () => api.post(`/api/bookings/${encodeURIComponent(b.reference)}/cancel`,
      reason.value.trim() ? { reason: reason.value.trim() } : undefined), 'Cancelling…');
    const refundStatus = result.refund?.status;
    toast(refundStatus === 'SUCCESS' ? `Booking cancelled. ${money(result.refund.amount)} refunded.`
      : refundStatus ? `Booking cancelled. Refund status: ${enumLabel(refundStatus)}.` : 'Booking cancelled.',
    { tone: 'success' });
  } catch (err) {
    toastError(err); // e.g. 422 when the 2-hour deadline has just passed
  }
  load();
}

function render(b, payments, refunds) {
  titleEl.replaceChildren(document.createTextNode(`Booking ${b.reference} `), statusBadge(b.status));
  subtitleEl.textContent = dateTimeRange(b.startTime, b.endTime);
  document.title = `Booking ${b.reference} · ParkIt`;

  actions.replaceChildren(...[
    b.status === 'PENDING_PAYMENT' && new Date(b.holdExpiresAt) > new Date()
      ? el('a', { class: 'btn btn-primary', href: urls.pay(b.reference) }, icon('credit-card'), 'Complete payment') : null,
    b.status === 'CONFIRMED' ? el('a', { class: 'btn btn-primary', href: urls.confirmation(b.reference) }, icon('qr-code'), 'Show QR code') : null,
    b.status === 'CONFIRMED' && b.customerCancellable
      ? el('button', { type: 'button', class: 'btn btn-outline-primary text-danger', dataset: { cancel: '' }, onclick: (e) => cancelBooking(b, e.currentTarget) },
        icon('x-circle'), 'Cancel booking') : null,
    b.status === 'CONFIRMED' && !b.customerCancellable
      ? el('button', { type: 'button', class: 'btn btn-outline-primary', disabled: true, dataset: { cancel: 'closed' }, 'aria-describedby': 'cancel-policy' },
        icon('lock'), 'Cancellation closed') : null,
  ].filter(Boolean)); // replaceChildren would print null as text

  const overstay = Number(b.overstayAmount) > 0;
  const policy = cancellationBlock(b);
  if (policy) policy.id = 'cancel-policy';

  root.replaceChildren(el('div', { class: 'row g-4' },
    el('div', { class: 'col-lg-7' },
      section('summary-h', 'Summary', el('div', { class: 'card-body' },
        el('dl', { class: 'dl-grid mb-3' },
          el('dt', {}, 'Reference'), el('dd', {}, el('code', {}, b.reference)),
          el('dt', {}, 'Status'), el('dd', {}, statusBadge(b.status)),
          el('dt', {}, 'Vehicle'), el('dd', {}, el('span', { class: 'vehicle-plate' }, b.registrationNumber), ' ', VEHICLE_LABEL[b.vehicleType] || b.vehicleType),
          el('dt', {}, 'Slot'), el('dd', {}, el('span', { dataset: { slot: b.slotNumber || '' } }, b.slotNumber || '—')),
          el('dt', {}, 'Scheduled'), el('dd', {}, dateTimeRange(b.startTime, b.endTime)),
          el('dt', {}, 'Booked'), el('dd', {}, dateTime(b.createdAt)),
          b.confirmedAt ? [el('dt', {}, 'Confirmed'), el('dd', {}, dateTime(b.confirmedAt))] : null,
          b.actualCheckIn ? [el('dt', {}, 'Checked in'), el('dd', {}, dateTime(b.actualCheckIn))] : null,
          b.actualCheckOut ? [el('dt', {}, 'Checked out'), el('dd', {}, dateTime(b.actualCheckOut))] : null,
          b.cancelledAt ? [el('dt', {}, 'Cancelled'), el('dd', {}, dateTime(b.cancelledAt))] : null,
          b.cancellationReason ? [el('dt', {}, 'Reason'), el('dd', {}, b.cancellationReason === 'CUSTOMER_REQUESTED' ? 'Cancelled by you' : b.cancellationReason)] : null),
        policy)),
      overstay ? section('overstay-h', 'Overstay', el('div', { class: 'card-body' },
        el('dl', { class: 'dl-grid mb-0' },
          el('dt', {}, 'Over by'), el('dd', {}, duration(b.overstayMinutes)),
          el('dt', {}, 'Charge'), el('dd', {}, money(b.overstayAmount)),
          el('dt', {}, 'Payment'), el('dd', {}, statusBadge(b.overstayPaymentStatus))))) : null,
      section('payments-h', 'Payments', paymentsTable(payments))),
    el('div', { class: 'col-lg-5' },
      refundsBlock(refunds),
      section('price-h', 'Price', el('div', { class: 'card-body' }, priceLines(b.price))))));
}

async function load() {
  if (!ref) {
    titleEl.textContent = 'No booking selected';
    subtitleEl.textContent = '';
    root.replaceChildren(el('div', { class: 'card' }, emptyState({ icon: 'question-circle', title: 'Open a booking from “My bookings”.', headingLevel: 2 })));
    return;
  }
  root.replaceChildren(loadingState('Loading booking…'));
  try {
    const path = `/api/bookings/${encodeURIComponent(ref)}`;
    const [b, payments, refunds] = await Promise.all([api.get(path), api.get(`${path}/payments`), api.get(`${path}/refunds`)]);
    render(b, payments, refunds);
  } catch (err) {
    titleEl.textContent = 'Booking';
    subtitleEl.textContent = '';
    actions.replaceChildren();
    root.replaceChildren(el('div', { class: 'card' }, err instanceof ApiError && err.isNotFound
      ? emptyState({ icon: 'search', title: 'Booking not found', text: 'It may belong to another account.', headingLevel: 2 })
      : errorState(err, load)));
  }
}

load();
