// Book parking (F3, step 1): vehicle + time -> server quote -> reserve.
//   GET  /api/vehicles                         (active vehicles only are offered)
//   POST /api/bookings/quote {vehicleId, startTime, endTime} -> QuoteResponse (no hold)
//   POST /api/bookings       {vehicleId, startTime, endTime} -> 201 BookingResponse:
//        the server allocates the slot and starts the 5-minute hold.
// Times are facility-local "YYYY-MM-DDTHH:mm" (IST) as the API expects. The customer
// never chooses a slot, and the price shown is always the server's quotation.
import { api, ApiError } from '../api.js';
import { bootPortal } from '../shell.js';
import {
  el, icon, emptyState, errorState, alertBox, showFieldErrors, clearFieldErrors, withButtonLoading, toastError,
} from '../ui.js';
import {
  dateTimeRange, dateTime, toFacilityLocalInput, addMinutesLocal, fromFacilityLocal,
} from '../format.js';
import { validate, required, formValues } from '../validation.js';
import { urls, priceLines, renderHoldBanner, VEHICLE_LABEL } from '../booking-common.js';

const form = document.getElementById('booking-form');
const quoteBody = document.querySelector('[data-quote-body]');
const startInput = form.elements.startTime;
const endInput = form.elements.endTime;
let quote = null;       // last server quote, valid only for `quotedFor`
let quotedFor = null;

await bootPortal();

/** Earliest bookable start: the next whole minute from now (IST). Any minute is allowed. */
function earliestStart() {
  const m = 60000;
  return toFacilityLocalInput(new Date(Math.ceil((Date.now() + 1000) / m) * m));
}

// ---------------------------------------------------------------- date + time pickers
// Each time is a date plus a free time box (any minute, e.g. 12:07 am). The hidden
// startTime / endTime inputs hold the combined "YYYY-MM-DDTHH:mm" value the API expects.
const startDate = document.getElementById('startDate');
const startClock = document.getElementById('startClock');
const endDate = document.getElementById('endDate');
const endClock = document.getElementById('endClock');
const summary = document.querySelector('[data-duration-summary]');
const MAX_MINUTES = 7 * 24 * 60;
let durationMinutes = 120; // kept when the arrival time moves

/** Hints the earliest time on `minLocal`'s date (the browser's picker greys out earlier times). */
function limitClock(clock, date, minLocal) {
  const [minDate, minTime] = (minLocal || '').split('T');
  if (minLocal && date === minDate) clock.min = minTime;
  else clock.removeAttribute('min');
}

function setPicker(dateInput, clock, local) {
  const [d, t] = local.split('T');
  dateInput.value = d;
  clock.value = t;
}

function minutesBetween(a, b) {
  const s = fromFacilityLocal(a);
  const e = fromFacilityLocal(b);
  return s && e ? Math.round((e - s) / 60000) : null;
}

function durationText(min) {
  const d = Math.floor(min / 1440);
  const h = Math.floor((min % 1440) / 60);
  const m = min % 60;
  const part = (n, word) => (n ? `${n} ${word}${n === 1 ? '' : 's'}` : null);
  return [part(d, 'day'), part(h, 'hour'), part(m, 'minute')].filter(Boolean).join(' ');
}

function renderSummary() {
  const min = minutesBetween(startInput.value, endInput.value);
  if (min === null) { summary.replaceChildren(); return; }
  let tone = '';
  let main;
  let detail = '';
  if (startInput.value < earliestStart()) {
    tone = 'is-invalid'; main = 'Arrival time has already passed'; detail = '· choose a later time';
  } else if (min <= 0) {
    tone = 'is-invalid'; main = 'Leaving time must be after arrival';
  } else if (min < 60) {
    tone = 'is-invalid'; main = `${durationText(min)}`; detail = '· minimum is 1 hour';
  } else if (min > MAX_MINUTES) {
    tone = 'is-invalid'; main = `${durationText(min)}`; detail = '· maximum is 7 days';
  } else {
    main = `Parking for ${durationText(min)}`;
  }
  summary.className = `duration-summary ${tone}`.trim();
  summary.replaceChildren(icon(tone ? 'exclamation-circle' : 'clock'),
    el('span', {}, main), detail ? el('span', { class: 'duration-detail' }, detail) : '');
}

function syncEndLimits() {
  endDate.min = startDate.value || startDate.min;
  if (startInput.value) endDate.max = addMinutesLocal(startInput.value, MAX_MINUTES).split('T')[0];
  limitClock(endClock, endDate.value, startInput.value ? addMinutesLocal(startInput.value, 60) : '');
  endInput.value = endDate.value && endClock.value ? `${endDate.value}T${endClock.value}` : '';
}

/** Arrival changed: keep the same parking duration by moving the leaving time with it. */
function onStartChange() {
  limitClock(startClock, startDate.value, earliestStart());
  startInput.value = startDate.value && startClock.value ? `${startDate.value}T${startClock.value}` : '';
  if (startInput.value) setPicker(endDate, endClock, addMinutesLocal(startInput.value, durationMinutes));
  syncEndLimits();
  renderSummary();
}

function onEndChange() {
  syncEndLimits();
  const min = minutesBetween(startInput.value, endInput.value);
  if (min && min >= 60 && min <= MAX_MINUTES) durationMinutes = min;
  renderSummary();
}

function setLimits() {
  const min = earliestStart();
  startDate.min = min.split('T')[0];
  startDate.max = toFacilityLocalInput(new Date(Date.now() + 30 * 86400000)).split('T')[0];
}

function quotePlaceholder() {
  quoteBody.replaceChildren(emptyState({
    icon: 'receipt', title: 'Get an instant price', headingLevel: 3,
    text: 'Choose your vehicle and time, then select “Get price”. Nothing is reserved until you continue.',
  }));
}

function invalidateQuote() {
  if (quote) {
    quote = null;
    quotedFor = null;
    quotePlaceholder();
  }
}

function requestBody() {
  const v = formValues(form);
  return { vehicleId: v.vehicleId ? Number(v.vehicleId) : null, startTime: v.startTime, endTime: v.endTime };
}

function showQuote(q, body, vehicle) {
  quote = q;
  quotedFor = JSON.stringify(body);
  const deadline = fromFacilityLocal(q.cancellationDeadlineLocal);
  const reserve = el('button', { type: 'button', class: 'btn btn-accent btn-lg w-100', disabled: !q.available, dataset: { reserve: '' } },
    icon('lock'), 'Reserve & continue to payment');
  reserve.addEventListener('click', () => createHold(reserve));

  quoteBody.replaceChildren(
    q.available
      ? el('div', { class: 'status-badge tone-success mb-3', dataset: { availability: 'available' } }, 'Slot available')
      : el('div', { class: 'mb-3', dataset: { availability: 'unavailable' } },
        alertBox('No slot is available for this vehicle type at that time. Try a different time.', 'warning')),
    el('dl', { class: 'dl-grid mb-3' },
      el('dt', {}, 'Vehicle'), el('dd', {}, el('span', { class: 'vehicle-plate' }, vehicle.registrationNumber), ' ', VEHICLE_LABEL[q.vehicleType] || q.vehicleType),
      el('dt', {}, 'When'), el('dd', { dataset: { quoteWhen: '' } }, dateTimeRange(q.startTime, q.endTime)),
      el('dt', {}, 'Slot'), el('dd', {}, 'Assigned automatically when you reserve')),
    priceLines(q.price),
    el('p', { class: 'small text-muted mt-3 mb-3', dataset: { cancellation: '' } },
      q.customerCancellable && deadline
        ? `Free cancellation until ${dateTime(deadline)} (2 hours before the start).`
        : 'This booking starts in less than 2 hours, so it cannot be cancelled once paid.'),
    reserve,
    el('p', { class: 'small text-muted mt-2 mb-0 text-center' }, 'Your slot is held for 5 minutes while you pay.'));
}

async function loadVehicles() {
  const select = form.elements.vehicleId;
  const vehicles = (await api.get('/api/vehicles')).filter((v) => v.active);
  if (vehicles.length === 0) {
    document.querySelector('[data-form-host]').replaceChildren(emptyState({
      icon: 'car-front', title: 'Add a vehicle first',
      text: 'You need an active vehicle before you can book parking.',
      action: el('a', { class: 'btn btn-accent btn-sm', href: '/customer/vehicles.html?add=1' }, icon('plus-lg'), 'Add vehicle'),
    }));
    quoteBody.replaceChildren(emptyState({ icon: 'receipt', title: 'No quote yet', headingLevel: 3 }));
    return [];
  }
  select.replaceChildren(...vehicles.map((v) => el('option', { value: v.id },
    `${v.registrationNumber} · ${VEHICLE_LABEL[v.vehicleType] || v.vehicleType}${v.electric ? ' (EV)' : ''}`)));
  return vehicles;
}

let vehicles = [];

async function getQuote(button) {
  clearFieldErrors(form);
  const values = formValues(form);
  const check = validate(values, {
    vehicleId: [required('Vehicle')],
    startTime: [required('Start')],
    endTime: [required('End'), [(v, all) => !all.startTime || v > all.startTime, 'End must be after the start.']],
  });
  if (!check.valid) { showFieldErrors(form, check); return; }
  const body = requestBody();
  try {
    const q = await withButtonLoading(button, () => api.post('/api/bookings/quote', body), 'Getting price…');
    showQuote(q, body, vehicles.find((v) => v.id === body.vehicleId));
  } catch (err) {
    showFieldErrors(form, err instanceof ApiError ? err : new ApiError(0));
  }
}

async function createHold(button) {
  const body = requestBody();
  if (!quote || JSON.stringify(body) !== quotedFor) { invalidateQuote(); return; }
  quoteBody.querySelector('[data-reserve-error]')?.remove();
  try {
    const booking = await withButtonLoading(button, () => api.post('/api/bookings', body), 'Reserving…');
    window.location.assign(urls.pay(booking.reference));
  } catch (err) {
    if (err instanceof ApiError && err.status === 409 && /hold already exists/i.test(err.message)) {
      await renderHoldBanner(document.querySelector('[data-hold-banner]'));
      document.querySelector('[data-hold-banner]').scrollIntoView({ block: 'nearest' });
    }
    if (err instanceof ApiError) {
      quoteBody.prepend(el('div', { class: 'mb-3', dataset: { reserveError: '' } }, alertBox(err.message)));
      if (err.status === 409 && err.errorCode === 'SLOT_UNAVAILABLE') button.disabled = true;
    } else {
      toastError(err);
    }
  }
}

form.addEventListener('submit', (e) => { e.preventDefault(); getQuote(form.querySelector('[type=submit]')); });
form.addEventListener('input', invalidateQuote);
form.addEventListener('change', invalidateQuote);
// Date and time inputs may report a change through either event, depending on the browser.
for (const ev of ['input', 'change']) {
  startDate.addEventListener(ev, onStartChange);
  startClock.addEventListener(ev, onStartChange);
  endDate.addEventListener(ev, onEndChange);
  endClock.addEventListener(ev, onEndChange);
}

setLimits();
quotePlaceholder();
try {
  vehicles = await loadVehicles();
  if (vehicles.length) {
    // Pre-fill: next bookable quarter hour, for 2 hours (the customer can change both).
    setPicker(startDate, startClock, earliestStart());
    onStartChange();
    const pre = new URLSearchParams(window.location.search).get('vehicle');
    if (pre && vehicles.some((v) => String(v.id) === pre)) form.elements.vehicleId.value = pre;
  }
} catch (err) {
  document.querySelector('[data-form-host]').replaceChildren(errorState(err, () => window.location.reload()));
}
renderHoldBanner(document.querySelector('[data-hold-banner]'));
