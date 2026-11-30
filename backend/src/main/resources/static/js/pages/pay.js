// Payment (F3, step 2).
//   GET  /api/bookings/{ref}                    -> BookingResponse (holdExpiresAt, slotNumber, price)
//   POST /api/bookings/{ref}/payments           Idempotency-Key header, body {simulatedOutcome}
//        201 new attempt (SUCCESS -> bookingStatus CONFIRMED, or FAILED: hold stays open)
//        200 replay of the same key, 410 HOLD_EXPIRED, 409 already paid
//   POST /api/bookings/{ref}/release-hold       -> BookingResponse
//
// Rules kept here:
// - The hold deadline is the server's holdExpiresAt; retries never extend it.
// - One payment in flight at a time (button disabled + guard).
// - An attempt's Idempotency-Key is kept until a definite answer arrives, so a retry
//   after a network error replays the same attempt instead of charging twice. A new
//   key is used only for a genuinely new attempt (after a declined payment).
// - "Confirmed" is shown only when the server reports bookingStatus CONFIRMED.
import { api, ApiError, idempotencyKey } from '../api.js';
import { bootPortal } from '../shell.js';
import {
  el, icon, alertBox, emptyState, errorState, loadingState, confirmDialog, toast, toastError, setButtonLoading,
} from '../ui.js';
import { money, dateTimeRange, dateTime, countdown, fromFacilityLocal } from '../format.js';
import { urls, refParam, priceLines, VEHICLE_LABEL } from '../booking-common.js';

const root = document.querySelector('[data-pay-root]');
const ref = refParam();
const KEY_STORE = `parkit:pay:${ref}`;
let timer = null;
let inFlight = false;
let attempts = 0;

await bootPortal();

function stopTimer() {
  if (timer) { clearInterval(timer); timer = null; }
}

function expiredView(booking, message) {
  stopTimer();
  sessionStorage.removeItem(KEY_STORE);
  root.replaceChildren(el('div', { class: 'card', dataset: { payState: 'expired' } }, emptyState({
    icon: 'hourglass-bottom', headingLevel: 2,
    title: booking?.status === 'CANCELLED' ? 'This hold was released' : 'Your payment hold has expired',
    text: message || 'The slot was released and no payment was taken. You can start a new booking for the same vehicle.',
    action: el('a', { class: 'btn btn-accent', href: booking?.vehicleId ? `${urls.book()}?vehicle=${booking.vehicleId}` : urls.book() },
      icon('arrow-repeat'), 'Start a new booking'),
  })));
}

function summaryCard(b, countdownEl, progress) {
  const deadline = fromFacilityLocal(b.cancellationDeadlineLocal);
  return el('section', { class: 'card', 'aria-labelledby': 'summary-h' },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title', id: 'summary-h' }, 'Booking summary'),
      el('code', {}, b.reference)),
    el('div', { class: 'card-body' },
      el('div', { class: 'text-center mb-3' },
        el('div', { class: 'text-muted small mb-1', id: 'hold-label' }, 'Time left to pay'),
        countdownEl, progress),
      el('div', { class: 'd-flex align-items-center gap-2 mb-3 flex-wrap' },
        el('span', { class: 'slot-chip', dataset: { slot: b.slotNumber } }, icon('p-square'), b.slotNumber),
        el('span', { class: 'text-muted small' }, 'Assigned to you automatically')),
      el('dl', { class: 'dl-grid mb-3' },
        el('dt', {}, 'Vehicle'), el('dd', {}, el('span', { class: 'vehicle-plate' }, b.registrationNumber), ' ', VEHICLE_LABEL[b.vehicleType] || b.vehicleType),
        el('dt', {}, 'When'), el('dd', {}, dateTimeRange(b.startTime, b.endTime))),
      priceLines(b.price),
      el('p', { class: 'small text-muted mt-3 mb-0' }, b.customerCancellable && deadline
        ? `Free cancellation until ${dateTime(deadline)}.` : 'Cannot be cancelled once paid (starts within 2 hours).')));
}

function payView(b) {
  const expiresAt = new Date(b.holdExpiresAt).getTime();
  const total = Math.max(1, expiresAt - new Date(b.createdAt).getTime());
  const countdownEl = el('div', { class: 'pay-countdown', role: 'timer', 'aria-labelledby': 'hold-label', dataset: { holdExpires: b.holdExpiresAt } });
  const bar = el('div', { style: { width: '100%' } });
  const progress = el('div', { class: 'hold-progress mt-2', 'aria-hidden': 'true' }, bar);
  const result = el('div', { 'aria-live': 'polite', dataset: { payResult: '' } });
  const payButton = el('button', { type: 'submit', class: 'btn btn-primary btn-lg w-100', dataset: { pay: '' } },
    icon('credit-card'), `Pay ${money(b.price?.total)}`);
  const announce = el('div', { class: 'visually-hidden', 'aria-live': 'polite' });
  let announcedMinute = null;

  const tick = () => {
    const ms = expiresAt - Date.now();
    countdownEl.textContent = countdown(ms);
    bar.style.width = `${Math.max(0, Math.min(100, (ms / total) * 100))}%`;
    const warn = ms <= 60000;
    countdownEl.classList.toggle('warning', warn && ms > 0);
    progress.classList.toggle('warning', warn);
    const minute = Math.ceil(ms / 60000);
    if (ms > 0 && minute !== announcedMinute && (minute <= 1 || minute % 2 === 1)) {
      announcedMinute = minute;
      announce.textContent = `${minute} minute${minute === 1 ? '' : 's'} left to pay.`;
    }
    if (ms <= 0 && !inFlight) {
      expiredView(b, 'You did not complete payment within 5 minutes, so the slot was released. No payment was taken.');
    }
  };

  const form = el('form', { novalidate: true, dataset: { payForm: '' } },
    el('fieldset', { class: 'mb-3' },
      el('legend', { class: 'form-label mb-2' }, 'Simulated payment result'),
      el('p', { class: 'small text-muted mb-2' }, 'Payments are simulated; no money is charged. Choose the outcome to try.'),
      el('div', { class: 'd-grid gap-2' },
        el('label', { class: 'outcome-option' },
          el('input', { class: 'form-check-input', type: 'radio', name: 'simulatedOutcome', value: 'SUCCESS', checked: true }),
          el('span', {}, el('span', { class: 'd-block fw-medium' }, 'Approve payment'), el('span', { class: 'd-block small text-muted' }, 'The bank accepts the payment.'))),
        el('label', { class: 'outcome-option' },
          el('input', { class: 'form-check-input', type: 'radio', name: 'simulatedOutcome', value: 'FAILURE' }),
          el('span', {}, el('span', { class: 'd-block fw-medium' }, 'Decline payment'), el('span', { class: 'd-block small text-muted' }, 'The bank declines; your slot stays held.'))))),
    result,
    payButton);

  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    if (inFlight) return; // never two payment requests at once
    inFlight = true;
    setButtonLoading(payButton, true, 'Processing payment…');
    form.querySelectorAll('input').forEach((i) => { i.disabled = true; });
    result.replaceChildren();
    const outcome = form.querySelector('input[name=simulatedOutcome]:checked').value;
    let key = sessionStorage.getItem(KEY_STORE);
    if (!key) { key = idempotencyKey(); sessionStorage.setItem(KEY_STORE, key); }
    try {
      const payment = await api.post(`/api/bookings/${encodeURIComponent(b.reference)}/payments`,
        { simulatedOutcome: outcome }, { headers: { 'Idempotency-Key': key } });
      sessionStorage.removeItem(KEY_STORE); // definite answer: the next attempt is a new one
      attempts += 1;
      if (payment.status === 'SUCCESS' && payment.bookingStatus === 'CONFIRMED') {
        stopTimer();
        result.replaceChildren(alertBox('Payment successful. Opening your confirmation…', 'success'));
        window.location.assign(urls.confirmation(b.reference));
        return;
      }
      result.replaceChildren(el('div', { dataset: { payFailed: String(attempts) } },
        alertBox(`Payment declined${payment.failureReason ? `: ${payment.failureReason.replace(/\.+$/, '')}` : ''}. Your slot is still held until the timer runs out — you can try again.`, 'danger')));
    } catch (err) {
      if (err instanceof ApiError && err.status === 410) {
        expiredView(b, err.message);
        return;
      }
      if (err instanceof ApiError && err.status === 409 && /already been paid/i.test(err.message)) {
        sessionStorage.removeItem(KEY_STORE);
        window.location.replace(urls.confirmation(b.reference));
        return;
      }
      if (err instanceof ApiError && err.isNetwork) {
        // Outcome unknown: keep the key so "Try again" replays this same attempt.
        result.replaceChildren(alertBox('We could not confirm the payment result. Select “Pay” again — you will not be charged twice.', 'warning'));
      } else {
        sessionStorage.removeItem(KEY_STORE);
        result.replaceChildren(alertBox(err instanceof ApiError ? err.message : 'Payment could not be completed.'));
      }
    } finally {
      inFlight = false;
      if (document.body.contains(payButton)) {
        setButtonLoading(payButton, false);
        form.querySelectorAll('input').forEach((i) => { i.disabled = false; });
        if (expiresAt - Date.now() <= 0) tick();
      }
    }
  });

  const release = el('button', { type: 'button', class: 'btn btn-ghost w-100 mt-2', dataset: { release: '' } }, 'Release this slot');
  release.addEventListener('click', async () => {
    const ok = await confirmDialog({
      title: 'Release this slot?', body: 'Your hold ends now and the slot becomes available to others. No payment is taken.',
      confirmText: 'Release slot', cancelText: 'Keep my slot', danger: true,
    });
    if (!ok) return;
    try {
      const released = await api.post(`/api/bookings/${encodeURIComponent(b.reference)}/release-hold`);
      toast('The slot was released.', { tone: 'info' });
      expiredView(released, 'You released this slot. No payment was taken.');
    } catch (err) {
      toastError(err);
    }
  });

  root.replaceChildren(el('div', { class: 'row g-4', dataset: { payState: 'open' } },
    el('div', { class: 'col-lg-7 order-2 order-lg-1' }, el('section', { class: 'card', 'aria-labelledby': 'pay-h' },
      el('div', { class: 'card-header' }, el('h2', { class: 'card-title', id: 'pay-h' }, 'Payment'),
        el('span', { class: 'status-badge tone-warning' }, 'Awaiting payment')),
      el('div', { class: 'card-body' }, form, release, announce))),
    el('div', { class: 'col-lg-5 order-1 order-lg-2' }, summaryCard(b, countdownEl, progress))));
  tick();
  timer = setInterval(tick, 1000);
}

async function load() {
  if (!ref) {
    root.replaceChildren(el('div', { class: 'card' }, emptyState({
      icon: 'question-circle', title: 'No booking selected', headingLevel: 2,
      action: el('a', { class: 'btn btn-accent btn-sm', href: urls.book() }, 'Book parking'),
    })));
    return;
  }
  root.replaceChildren(loadingState('Loading your hold…'));
  try {
    const b = await api.get(`/api/bookings/${encodeURIComponent(ref)}`);
    if (b.status === 'CANCELLED' && b.recordType === 'BOOKING') {
      window.location.replace(urls.details(ref)); // a paid booking that was later cancelled
    } else if (['CONFIRMED', 'CHECKED_IN', 'COMPLETED'].includes(b.status)) {
      window.location.replace(urls.confirmation(ref));
    } else if (b.status === 'PENDING_PAYMENT' && new Date(b.holdExpiresAt).getTime() > Date.now()) {
      payView(b);
    } else if (b.status === 'PENDING_PAYMENT' || b.status === 'PAYMENT_EXPIRED' || b.status === 'CANCELLED') {
      expiredView(b);
    } else {
      root.replaceChildren(el('div', { class: 'card' }, emptyState({
        icon: 'info-circle', title: 'This booking cannot be paid', headingLevel: 2,
        action: el('a', { class: 'btn btn-outline-primary btn-sm', href: urls.details(ref) }, 'View booking'),
      })));
    }
  } catch (err) {
    root.replaceChildren(el('div', { class: 'card' }, err instanceof ApiError && err.isNotFound
      ? emptyState({ icon: 'search', title: 'Booking not found', headingLevel: 2 })
      : errorState(err, load)));
  }
}

load();
