/**
 * Shared pieces of the customer booking flow (F3). Prices are always the server's
 * PriceBreakdown (billableHours, fullDays, remainderHours, hourlyRate, dailyRate,
 * dayCharge, hourCharge, total); nothing here calculates a price.
 */
import { api } from './api.js';
import { el, icon } from './ui.js';
import { money, dateTimeRange, countdown } from './format.js';

export const urls = {
  book: () => '/customer/book.html',
  pay: (ref) => `/customer/pay.html?ref=${encodeURIComponent(ref)}`,
  confirmation: (ref) => `/customer/confirmation.html?ref=${encodeURIComponent(ref)}`,
  details: (ref) => `/customer/booking.html?ref=${encodeURIComponent(ref)}`,
  qr: (ref) => `/api/bookings/${encodeURIComponent(ref)}/qr`,
};

export const VEHICLE_LABEL = { CAR: 'Car', BIKE: 'Bike' };

/** The ?ref= of the current page, or null. */
export function refParam() {
  const ref = new URLSearchParams(window.location.search).get('ref');
  return ref && ref.trim() ? ref.trim() : null;
}

/** Line items of the server's PriceBreakdown, as returned by quote and booking responses. */
export function priceLines(price) {
  if (!price) return el('p', { class: 'text-muted mb-0' }, 'Price unavailable.');
  const lines = [];
  if (Number(price.fullDays) > 0) {
    lines.push([`${price.fullDays} × full day at ${money(price.dailyRate)}`, money(price.dayCharge)]);
  }
  if (Number(price.remainderHours) > 0) {
    lines.push([`${price.remainderHours} × hour at ${money(price.hourlyRate)}`, money(price.hourCharge)]);
  }
  return el('div', {},
    el('ul', { class: 'price-lines mb-3', dataset: { priceLines: '' } },
      lines.map(([label, amount]) => el('li', {}, el('span', {}, label), el('span', { class: 'amount' }, amount))),
      el('li', { class: 'text-muted' }, el('span', {}, 'Billable time'),
        el('span', {}, `${price.billableHours} hour${Number(price.billableHours) === 1 ? '' : 's'}`))),
    el('div', { class: 'd-flex justify-content-between align-items-end' },
      el('span', { class: 'fw-medium' }, 'Total'),
      el('span', { class: 'quote-total', dataset: { total: price.total } }, money(price.total))));
}

/** Banner for an existing unexpired hold (GET /api/bookings/hold; 204 = none). */
export async function renderHoldBanner(container, { exceptRef } = {}) {
  if (!container) return null;
  try {
    const hold = await api.get('/api/bookings/hold');
    if (!hold || hold.reference === exceptRef) return null;
    const left = el('span', { class: 'fw-semibold tabular' });
    const expires = new Date(hold.holdExpiresAt).getTime();
    const tick = () => {
      const ms = expires - Date.now();
      left.textContent = countdown(ms);
      if (ms <= 0) { clearInterval(timer); container.replaceChildren(); }
    };
    const timer = setInterval(tick, 1000);
    tick();
    container.replaceChildren(el('div', { class: 'alert alert-warning d-flex flex-wrap align-items-center gap-2 mb-4', role: 'status', dataset: { holdBanner: hold.reference } },
      icon('hourglass-split'),
      el('span', { class: 'flex-grow-1' }, 'You have a slot on hold for ', el('strong', {}, hold.registrationNumber), ` (${dateTimeRange(hold.startTime, hold.endTime)}). `,
        left, ' left to pay.'),
      el('a', { class: 'btn btn-primary btn-sm', href: urls.pay(hold.reference) }, 'Complete payment')));
    return hold;
  } catch {
    return null;
  }
}
