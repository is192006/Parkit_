// Confirmation (F3, step 3).
//   GET /api/bookings/{ref}           -> BookingResponse
//   GET /api/bookings/{ref}/payments  -> PaymentResponse[] (the successful attempt's reference)
//   GET /api/bookings/{ref}/qr        -> PNG, CONFIRMED only, owner only, no-store.
// The QR encodes only the opaque booking reference (server-side, FR-47); this page
// never builds QR content itself. "Confirmed" is shown only for status CONFIRMED.
import { api, ApiError } from '../api.js';
import { bootPortal } from '../shell.js';
import { el, icon, emptyState, errorState, loadingState, statusBadge } from '../ui.js';
import { money, dateTimeRange, dateTime, fromFacilityLocal } from '../format.js';
import { urls, refParam, VEHICLE_LABEL } from '../booking-common.js';
import { downloadBookingIcs } from '../ics.js';

const root = document.querySelector('[data-confirmation]');
const titleEl = document.querySelector('[data-confirm-title]');
const subtitleEl = document.querySelector('[data-confirm-subtitle]');
const ref = refParam();

await bootPortal();

/** Facility name for the receipt and calendar entry; decorative, so failures fall back. */
async function facilityName() {
  try {
    const f = await api.get('/api/facility', { notifyUnauthorized: false });
    return f?.facilityName || 'ParkIt';
  } catch {
    return 'ParkIt';
  }
}

function confirmedView(b, payments, facility) {
  const paid = payments.find((p) => p.paymentType === 'BOOKING' && p.status === 'SUCCESS');
  const deadline = fromFacilityLocal(b.cancellationDeadlineLocal);
  titleEl.textContent = 'Booking confirmed';
  subtitleEl.textContent = 'Show the QR code at the entrance. We have saved this booking in “My bookings”.';
  document.title = 'Booking confirmed · ParkIt';

  const qr = el('img', {
    src: urls.qr(b.reference), width: '220', height: '220',
    alt: `QR code for booking ${b.reference}`, dataset: { qr: b.reference },
  });
  qr.addEventListener('error', () => qr.replaceWith(el('p', { class: 'text-muted small' }, 'The QR code could not be loaded. Use the booking reference at the entrance.')));

  const detailsUrl = new URL(urls.details(b.reference), window.location.origin).href;
  // Shown only when printing (Bootstrap d-print-*): turns the page into a receipt.
  const receiptHeader = el('div', { class: 'receipt-header d-none d-print-flex', dataset: { receiptHeader: '' } },
    el('div', {},
      el('div', { class: 'receipt-brand' }, el('span', { class: 'brand-mark', 'aria-hidden': 'true' }, 'P'), facility),
      el('div', { class: 'small text-muted' }, 'Parking booking receipt')),
    el('div', { class: 'text-end small' },
      el('div', { class: 'fw-semibold' }, `Receipt for ${b.reference}`),
      el('div', { class: 'text-muted' }, `Printed ${dateTime(new Date())}`)));

  root.replaceChildren(receiptHeader, el('div', { class: 'row g-4', dataset: { confirmState: 'confirmed' } },
    el('div', { class: 'col-lg-5' }, el('section', { class: 'card h-100 text-center', 'aria-labelledby': 'qr-h' }, el('div', { class: 'card-body p-4' },
      el('span', { class: 'success-mark mb-3' }, icon('check-lg')),
      el('h2', { class: 'h5', id: 'qr-h' }, 'Your entry pass'),
      el('div', { class: 'qr-frame my-3' }, qr),
      el('div', { class: 'text-muted small mb-1' }, 'Booking reference'),
      el('div', { class: 'reference-code mb-3', dataset: { reference: b.reference } }, b.reference),
      el('a', { class: 'btn btn-outline-primary btn-sm d-print-none', href: urls.qr(b.reference), download: `parkit-${b.reference}.png` },
        icon('download'), 'Download QR code'),
      el('p', { class: 'small text-muted mt-3 mb-0' }, 'The code contains only your booking reference.')))),
    el('div', { class: 'col-lg-7' }, el('section', { class: 'card h-100', 'aria-labelledby': 'conf-details-h' },
      el('div', { class: 'card-header' }, el('h2', { class: 'card-title', id: 'conf-details-h' }, 'Booking details'), statusBadge(b.status)),
      el('div', { class: 'card-body' },
        el('div', { class: 'd-flex align-items-center gap-2 mb-4 flex-wrap' },
          el('span', { class: 'slot-chip', dataset: { slot: b.slotNumber } }, icon('p-square'), b.slotNumber),
          el('span', { class: 'text-muted' }, 'Your parking slot')),
        el('dl', { class: 'dl-grid mb-4' },
          el('dt', {}, 'When'), el('dd', {}, dateTimeRange(b.startTime, b.endTime)),
          el('dt', {}, 'Vehicle'), el('dd', {}, el('span', { class: 'vehicle-plate' }, b.registrationNumber), ' ', VEHICLE_LABEL[b.vehicleType] || b.vehicleType),
          el('dt', {}, 'Amount paid'), el('dd', { class: 'fw-semibold' }, money(paid?.amount ?? b.price?.total)),
          paid ? [el('dt', {}, 'Payment reference'), el('dd', {}, el('code', {}, paid.transactionReference || '—'))] : null,
          el('dt', {}, 'Confirmed'), el('dd', {}, dateTime(b.confirmedAt)),
          el('dt', {}, 'Cancellation'), el('dd', {}, b.customerCancellable && deadline
            ? `Free until ${dateTime(deadline)}` : 'No longer cancellable')),
        el('div', { class: 'alert alert-info d-flex gap-2', role: 'status' }, icon('info-circle-fill'),
          el('div', {}, 'Arrive within 15 minutes of your start time. Later arrivals are treated as a no-show.')),
        el('div', { class: 'd-flex flex-wrap gap-2 mb-2 d-print-none', dataset: { receiptActions: '' } },
          el('button', { type: 'button', class: 'btn btn-outline-primary', dataset: { action: 'print-receipt' }, onclick: () => window.print() },
            icon('printer'), 'Print / save receipt'),
          el('button', {
            type: 'button', class: 'btn btn-outline-primary', dataset: { action: 'add-to-calendar' },
            onclick: () => downloadBookingIcs(b, { facilityName: facility, detailsUrl }),
          }, icon('calendar-plus'), 'Add to calendar')),
        el('div', { class: 'd-flex flex-wrap gap-2 d-print-none' },
          el('a', { class: 'btn btn-primary', href: urls.details(b.reference) }, 'View booking'),
          el('a', { class: 'btn btn-outline-primary', href: '/customer/bookings.html' }, 'My bookings'),
          el('a', { class: 'btn btn-ghost', href: urls.book() }, icon('plus-lg'), 'Book another')))))));
}

async function load() {
  if (!ref) {
    titleEl.textContent = 'No booking selected';
    subtitleEl.textContent = '';
    root.replaceChildren(el('div', { class: 'card' }, emptyState({ icon: 'question-circle', title: 'Open a booking from “My bookings”.', headingLevel: 2 })));
    return;
  }
  root.replaceChildren(loadingState('Loading your booking…'));
  try {
    const b = await api.get(`/api/bookings/${encodeURIComponent(ref)}`);
    if (b.status === 'PENDING_PAYMENT') { window.location.replace(urls.pay(ref)); return; }
    if (b.status !== 'CONFIRMED') { window.location.replace(urls.details(ref)); return; }
    const [payments, facility] = await Promise.all([
      api.get(`/api/bookings/${encodeURIComponent(ref)}/payments`),
      facilityName(),
    ]);
    confirmedView(b, payments, facility);
  } catch (err) {
    titleEl.textContent = 'Booking';
    subtitleEl.textContent = '';
    root.replaceChildren(el('div', { class: 'card' }, err instanceof ApiError && err.isNotFound
      ? emptyState({ icon: 'search', title: 'Booking not found', headingLevel: 2 })
      : errorState(err, load)));
  }
}

load();
