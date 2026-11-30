// Arrival desk (F5). Every decision comes from the server; this page only shows it:
//   GET  /api/admin/bookings/{ref}/verify            -> VerificationResponse (canCheckIn, reason, window,
//                                                       facilityOpen, slotOccupiedByOverstay, outstandingOverstay)
//   GET  /api/admin/bookings/{ref}/payments          -> PaymentResponse[]
//   POST /api/admin/bookings/{ref}/check-in          -> AdminBookingResponse; early check-in and reassignment
//                                                       (BR-17, BR-26) happen server-side; 422 = no-show or
//                                                       wait ended without a slot (already committed)
//   POST /api/admin/bookings/{ref}/reassignment-wait -> starts the single 15-minute wait (BR-26)
//   POST /api/admin/bookings/{ref}/check-out         -> COMPLETED; overstay assessed (BR-19)
//   POST /api/admin/bookings/{ref}/overstay-payment  -> 201 collected, 200 already collected
//   GET  /api/admin/dashboard, /api/admin/reports/occupancy, /api/admin/bookings?status&from&to (today's lists)
// After every action the booking is verified again, so the panel always shows the server's state.
import { api, ApiError } from '../api.js';
import { bootPortal } from '../shell.js';
import {
  el, icon, statusBadge, toast, confirmDialog, emptyState, errorState, alertBox, withButtonLoading,
} from '../ui.js';
import { money, time, dateTime, dateTimeRange, enumLabel, countdown, statusInfo } from '../format.js';
import { TYPE_LABEL, adminUrls, detailList } from '../admin-common.js';
import { cameraSupported, cameraErrorMessage, startCameraScan, decodeImageFile, isBookingReference } from '../qr-scanner.js';

const root = document.querySelector('[data-page-root]');
const actions = document.querySelector('[data-page-actions]');
let current = null;      // { verification, payments } of the booking on screen
let waitTimer = null;
let scanner = null;      // active camera scan
let today = null;        // facility-local date from the dashboard
let activeTab = 'arrivals'; // kept across refreshes of today's lists

await bootPortal();

// ------------------------------------------------------------------ layout
const stats = el('div', { class: 'row row-cols-2 row-cols-sm-3 row-cols-xl-5 g-3 mb-4', dataset: { deskStats: '' } });
const refInput = el('input', {
  class: 'form-control form-control-lg', id: 'desk-ref', name: 'reference', autocomplete: 'off', autocapitalize: 'off',
  spellcheck: 'false', maxlength: 64, placeholder: 'Booking reference', 'aria-describedby': 'desk-ref-help', required: true,
});
const verifyForm = el('form', { class: 'mb-3', novalidate: true, dataset: { verifyForm: '' } },
  el('label', { class: 'form-label', for: 'desk-ref' }, 'Booking reference'),
  el('div', { class: 'input-group input-group-lg' }, refInput,
    el('button', { type: 'submit', class: 'btn btn-primary', dataset: { action: 'verify' } }, icon('search'), 'Verify')),
  el('div', { class: 'form-text', id: 'desk-ref-help' }, 'Type the reference from the confirmation, or scan the customer’s QR code.'));
const video = el('video', { class: 'scanner-video', 'aria-label': 'Camera preview', muted: true, playsinline: true });
const scanStatus = el('div', { class: 'small text-muted', role: 'status', 'aria-live': 'polite', dataset: { scanStatus: '' } });
const scannerBox = el('div', { class: 'scanner-box mb-3', hidden: true, dataset: { scanner: '' } },
  video, el('div', { class: 'scanner-frame', 'aria-hidden': 'true' }),
  el('div', { class: 'd-flex justify-content-between align-items-center gap-2 mt-2' },
    el('span', { class: 'small text-muted' }, 'Hold the QR code inside the frame.'),
    el('button', { type: 'button', class: 'btn btn-outline-primary', dataset: { action: 'stop-scan' }, onclick: stopScan }, icon('x-lg'), 'Stop')));
// Opened by the "Upload photo" button; hidden but labelled for assistive technology.
const photoInput = el('input', {
  type: 'file', accept: 'image/*', capture: 'environment', class: 'visually-hidden', id: 'desk-photo', tabindex: '-1',
  'aria-label': 'Photo of the booking QR code',
});
const scanButtons = el('div', { class: 'd-flex flex-wrap gap-2' },
  el('button', { type: 'button', class: 'btn btn-accent btn-lg', dataset: { action: 'scan' }, onclick: startScan }, icon('qr-code-scan'), 'Scan QR'),
  el('button', { type: 'button', class: 'btn btn-outline-primary btn-lg', dataset: { action: 'upload-photo' }, onclick: () => photoInput.click() }, icon('image'), 'Upload photo'),
  photoInput);
const result = el('div', { dataset: { result: '' }, 'aria-live': 'polite' });
const todayBox = el('div', { dataset: { today: '' } });

root.replaceChildren(stats,
  el('div', { class: 'row g-4' },
    el('div', { class: 'col-lg-7' },
      el('div', { class: 'card mb-4' }, el('div', { class: 'card-body' },
        el('h2', { class: 'h5 mb-3' }, 'Verify a booking'), verifyForm, scannerBox, scanButtons, scanStatus)),
      result),
    el('div', { class: 'col-lg-5' }, todayBox)));
actions.append(el('button', { type: 'button', class: 'btn btn-outline-primary', dataset: { action: 'refresh' }, onclick: (e) => withButtonLoading(e.currentTarget, refreshAll, 'Refreshing…') },
  icon('arrow-clockwise'), 'Refresh'));
result.append(placeholder());

function placeholder() {
  return el('div', { class: 'card' }, emptyState({
    icon: 'qr-code', title: 'No booking selected', headingLevel: 2,
    text: 'Verify a reference, or choose a booking from today’s lists.',
  }));
}

verifyForm.addEventListener('submit', (e) => {
  e.preventDefault();
  const ref = refInput.value.trim();
  if (!ref) {
    refInput.classList.add('is-invalid');
    refInput.focus();
    return;
  }
  refInput.classList.remove('is-invalid');
  lookup(ref, e.submitter);
});

// ------------------------------------------------------------------ scanning
let scanSession = 0;    // bumps on every start/stop, so a camera that finishes starting after Stop is released

async function startScan() {
  if (scanner || scannerBox.hidden === false) return;
  const session = ++scanSession;
  if (!cameraSupported()) {
    scanStatus.textContent = 'Live scanning needs HTTPS or this computer’s own address. Upload a photo or type the reference.';
    return;
  }
  scannerBox.hidden = false;
  scanStatus.textContent = 'Starting camera…';
  try {
    const started = await startCameraScan(video, (text) => {
      scanner = null;
      scannerBox.hidden = true;
      acceptScanned(text);
    });
    if (session !== scanSession) { started.stop(); return; } // stopped while the camera was starting
    scanner = started;
    if (!scannerBox.hidden) scanStatus.textContent = 'Scanning…';
  } catch (err) {
    if (session !== scanSession) return;
    scanner = null;
    scannerBox.hidden = true;
    scanStatus.textContent = cameraErrorMessage(err);
  }
}

function stopScan() {
  scanSession += 1;
  scanner?.stop();
  scanner = null;
  scannerBox.hidden = true;
  scanStatus.textContent = 'Scanning stopped.';
}

photoInput.addEventListener('change', async () => {
  const file = photoInput.files?.[0];
  photoInput.value = '';
  if (!file) return;
  scanStatus.textContent = 'Reading the photo…';
  try {
    const text = await decodeImageFile(file);
    if (!text) {
      scanStatus.textContent = 'No QR code was found in that photo. Try again closer and in focus, or type the reference.';
      return;
    }
    acceptScanned(text);
  } catch {
    scanStatus.textContent = 'That image could not be read. Try another photo or type the reference.';
  }
});

/** Uses a decoded QR text only if it looks like a booking reference. */
function acceptScanned(text) {
  if (!isBookingReference(text)) {
    scanStatus.textContent = 'This QR code is not a ParkIt booking code. Ask for the booking confirmation, or type the reference.';
    return;
  }
  scanStatus.textContent = 'QR code read.';
  refInput.value = text;
  lookup(text);
}

// ------------------------------------------------------------------ verification
async function lookup(ref, button) {
  stopWaitTimer();
  result.setAttribute('aria-busy', 'true');
  const run = async () => {
    const enc = encodeURIComponent(ref);
    const [verification, payments] = await Promise.all([
      api.get(`/api/admin/bookings/${enc}/verify`), api.get(`/api/admin/bookings/${enc}/payments`),
    ]);
    current = { verification, payments };
    renderResult();
  };
  try {
    if (button) await withButtonLoading(button, run, 'Verifying…');
    else await run();
  } catch (err) {
    current = null;
    const notFound = err instanceof ApiError && err.status === 404;
    result.replaceChildren(el('div', { class: 'card', dataset: { verifyError: notFound ? 'not-found' : 'error' } }, notFound
      ? emptyState({ icon: 'journal-x', title: 'Booking not found', headingLevel: 2, text: `No booking has the reference “${ref}”. Check it and try again.` })
      : errorState(err, () => lookup(ref))));
  } finally {
    result.setAttribute('aria-busy', 'false');
  }
}

function reverify() {
  if (current) return lookup(current.verification.booking.booking.reference);
  return Promise.resolve();
}

function stopWaitTimer() {
  if (waitTimer) { clearInterval(waitTimer); waitTimer = null; }
}

function paymentSummary(payments) {
  const bookingPayments = payments.filter((p) => p.paymentType === 'BOOKING');
  const paid = bookingPayments.find((p) => p.status === 'SUCCESS');
  if (paid) return el('span', {}, statusBadge('SUCCESS', 'Paid'), ` ${money(paid.amount)} · ${enumLabel(paid.paymentMethod)}`);
  const last = bookingPayments[bookingPayments.length - 1];
  return last ? statusBadge(last.status) : el('span', { class: 'text-muted' }, 'No payment');
}

function overstayRow(b, outstanding) {
  if (!(Number(b.overstayAmount) > 0) && !(Number(outstanding) > 0)) return null;
  return ['Overstay', el('span', { dataset: { overstay: b.overstayPaymentStatus || '' } },
    `${b.overstayMinutes} min · ${money(b.overstayAmount)} `, b.overstayPaymentStatus ? statusBadge(b.overstayPaymentStatus) : null)];
}

function renderResult() {
  stopWaitTimer();
  const v = current.verification;
  const a = v.booking;
  const b = a.booking;
  const waitActive = a.reassignmentWaitUntil && !a.waitResolvedAt && new Date(a.reassignmentWaitUntil).getTime() > Date.now();

  // Server verdict banner.
  let banner;
  if (v.canCheckIn && v.slotOccupiedByOverstay) {
    banner = alertBox(el('span', {}, el('strong', {}, 'Check-in is open, but the slot is taken. '),
      'The assigned slot is still occupied by an overstaying vehicle. Checking in moves the customer to a free slot if there is one; if none is free, start a reassignment wait.'), 'warning');
  } else if (v.canCheckIn) {
    banner = alertBox(el('span', {}, el('strong', {}, 'Ready to check in. '), `Slot ${b.slotNumber} is assigned.`), 'success');
  } else if (b.status === 'COMPLETED') {
    banner = alertBox(`Checked out ${dateTime(b.actualCheckOut)}.`, 'info');
  } else if (b.status === 'CHECKED_IN') {
    banner = alertBox(el('span', {}, el('strong', {}, 'Parked. '), `In slot ${b.slotNumber} since ${time(b.actualCheckIn)}; booked until ${dateTime(b.endTime)}.`), 'info');
  } else if (v.reason) {
    banner = alertBox(v.reason, b.status === 'CONFIRMED' ? 'warning' : 'danger');
  }
  banner?.setAttribute('data-verdict', v.canCheckIn ? 'can-check-in' : b.status);

  const waitInfo = waitActive ? (() => {
    const left = el('strong', { role: 'timer', 'aria-live': 'off' });
    const until = new Date(a.reassignmentWaitUntil).getTime();
    const tick = () => {
      const ms = until - Date.now();
      left.textContent = countdown(ms);
      if (ms <= 0) { stopWaitTimer(); setTimeout(reverify, 1500); }
    };
    tick();
    waitTimer = setInterval(tick, 1000);
    return el('div', { class: 'alert alert-info d-flex flex-wrap gap-2 align-items-center', role: 'status', dataset: { waitActive: '' } },
      icon('hourglass-split'), el('span', { class: 'flex-grow-1' }, 'Reassignment wait in progress. Retry check-in when a slot frees up. Time left:'), left);
  })() : null;

  const buttons = [];
  if (v.canCheckIn) {
    buttons.push(el('button', { type: 'button', class: 'btn btn-accent btn-lg', dataset: { action: 'check-in' }, onclick: (e) => checkIn(e.currentTarget) },
      icon('box-arrow-in-right'), 'Check in'));
  }
  if (b.status === 'CONFIRMED' && v.slotOccupiedByOverstay && !a.reassignmentWaitUntil) {
    buttons.push(el('button', { type: 'button', class: 'btn btn-outline-primary btn-lg', dataset: { action: 'start-wait' }, onclick: (e) => startWait(e.currentTarget) },
      icon('hourglass-split'), 'Start reassignment wait'));
  }
  if (b.status === 'CHECKED_IN') {
    buttons.push(el('button', { type: 'button', class: 'btn btn-primary btn-lg', dataset: { action: 'check-out' }, onclick: (e) => checkOut(e.currentTarget) },
      icon('box-arrow-right'), 'Check out'));
  }
  if (b.overstayPaymentStatus === 'PENDING') {
    buttons.push(el('button', { type: 'button', class: 'btn btn-accent btn-lg', dataset: { action: 'collect-overstay' }, onclick: (e) => collectOverstay(e.currentTarget) },
      icon('cash-coin'), `Collect ${money(b.overstayAmount)} overstay`));
  }

  result.replaceChildren(el('div', { class: 'card desk-result', dataset: { booking: b.reference, status: b.status } },
    el('div', { class: 'card-header' },
      el('h2', { class: 'card-title d-flex align-items-center gap-2 flex-wrap' }, 'Booking ', el('code', {}, b.reference)),
      statusBadge(b.status)),
    el('div', { class: 'card-body' },
      banner, waitInfo,
      el('div', { class: 'desk-plate-row' },
        el('span', { class: 'vehicle-plate desk-plate', dataset: { plate: '' } }, b.registrationNumber),
        el('span', { class: 'text-muted' }, TYPE_LABEL[b.vehicleType] || ''),
        el('span', { class: 'desk-slot ms-auto', dataset: { slot: b.slotNumber || '' } }, el('span', { class: 'small text-muted d-block' }, 'Slot'), b.slotNumber || '—')),
      detailList([
        ['Customer', el('span', {}, a.customerName, el('span', { class: 'text-muted' }, ` · ${a.customerEmail}`))],
        ['Booked', dateTimeRange(b.startTime, b.endTime)],
        b.status === 'CONFIRMED' && v.checkInOpensAt ? ['Check-in window', `${time(v.checkInOpensAt)} – ${time(v.checkInDeadline)}`] : null,
        ['Payment', paymentSummary(current.payments)],
        b.actualCheckIn ? ['Checked in', dateTime(b.actualCheckIn)] : null,
        b.actualCheckOut ? ['Checked out', dateTime(b.actualCheckOut)] : null,
        a.reassignmentWaitUntil ? ['Reassignment wait', a.waitResolvedAt ? `Resolved ${time(a.waitResolvedAt)}` : `Until ${time(a.reassignmentWaitUntil)}`] : null,
        overstayRow(b, v.outstandingOverstay),
        !v.facilityOpen ? ['Facility', statusBadge('INACTIVE', 'Closed now')] : null,
      ]),
      buttons.length ? el('div', { class: 'd-flex flex-wrap gap-2 mt-4', dataset: { deskActions: '' } }, buttons) : null,
      el('a', { class: 'd-inline-block mt-3 small', href: adminUrls.booking(b.reference) }, 'Open full booking details', icon('arrow-right')))));
}

// ------------------------------------------------------------------ actions
/** Runs an action, then re-verifies and refreshes today's lists whatever the outcome. */
async function act(button, busyText, call, onOk) {
  try {
    const res = await withButtonLoading(button, call, busyText);
    onOk(res);
  } catch (err) {
    // 422/409 carry the server's explanation; a rejected check-in may already have changed the booking.
    toast(err instanceof ApiError ? err.message : 'The action could not be completed.', { tone: 'danger', title: 'Not done' });
  }
  await Promise.all([reverify(), loadToday()]);
}

function checkIn(button) {
  const ref = current.verification.booking.booking.reference;
  const before = current.verification.booking.booking.slotNumber;
  return act(button, 'Checking in…', () => api.post(`/api/admin/bookings/${encodeURIComponent(ref)}/check-in`), (res) => {
    const slot = res.booking.slotNumber;
    toast(slot !== before ? `Checked in. Reassigned from slot ${before} to slot ${slot}.` : `Checked in to slot ${slot}.`,
      { tone: 'success', title: 'Checked in' });
  });
}

async function startWait(button) {
  const ok = await confirmDialog({
    title: 'Start reassignment wait?', confirmText: 'Start wait',
    body: 'The customer can wait up to 15 minutes for a slot. This can be used once per booking. If no slot frees up, the booking is cancelled and refunded in full.',
  });
  if (!ok) return;
  const ref = current.verification.booking.booking.reference;
  await act(button, 'Starting…', () => api.post(`/api/admin/bookings/${encodeURIComponent(ref)}/reassignment-wait`),
    () => toast('Reassignment wait started.', { tone: 'success' }));
}

async function checkOut(button) {
  const b = current.verification.booking.booking;
  const ok = await confirmDialog({
    title: `Check out ${b.registrationNumber}?`, confirmText: 'Check out',
    body: `Booked until ${dateTime(b.endTime)}. Leaving after that is an overstay, and the penalty is worked out by the system.`,
  });
  if (!ok) return;
  await act(button, 'Checking out…', () => api.post(`/api/admin/bookings/${encodeURIComponent(b.reference)}/check-out`), (res) => {
    const pen = Number(res.booking.overstayAmount) > 0;
    toast(pen ? `Checked out with an overstay of ${res.booking.overstayMinutes} min. Collect ${money(res.booking.overstayAmount)}.`
      : 'Checked out. No overstay.', { tone: pen ? 'warning' : 'success', title: 'Checked out' });
  });
}

async function collectOverstay(button) {
  const b = current.verification.booking.booking;
  const ok = await confirmDialog({
    title: 'Collect overstay penalty?', confirmText: `Collect ${money(b.overstayAmount)}`,
    body: `Record ${money(b.overstayAmount)} paid at the counter for ${b.registrationNumber} (simulated).`,
  });
  if (!ok) return;
  await act(button, 'Recording…', () => api.post(`/api/admin/bookings/${encodeURIComponent(b.reference)}/overstay-payment`, undefined, { as: 'response' }),
    (res) => toast(res.status === 200 ? 'This overstay was already collected.' : 'Overstay payment recorded.', { tone: 'success' }));
}

// ------------------------------------------------------------------ today
function stat(id, label, value, iconName, tone) {
  return el('div', { class: 'col' }, el('div', { class: `card stat-card h-100${tone ? ` tone-${tone}` : ''}`, dataset: { stat: id } },
    el('div', { class: 'card-body py-3' },
      el('div', { class: 'd-flex justify-content-between align-items-center' },
        el('span', { class: 'stat-label' }, label), el('span', { class: `stat-icon${tone ? ` ${tone}` : ''}` }, icon(iconName))),
      el('div', { class: 'stat-value', dataset: { value: '' } }, String(value)))));
}

function listRows(items, renderMeta, emptyText, kind) {
  if (!items.length) return el('p', { class: 'text-muted small p-3 mb-0', dataset: { empty: kind } }, emptyText);
  return el('ul', { class: 'list-group list-group-flush' }, items.map((r) => {
    const b = r.booking;
    return el('li', { class: 'list-group-item d-flex align-items-center gap-3', dataset: { row: b.reference } },
      el('div', { class: 'flex-grow-1 min-w-0' },
        el('div', { class: 'd-flex flex-wrap align-items-center gap-2' },
          el('span', { class: 'vehicle-plate' }, b.registrationNumber), el('span', { class: 'small text-muted' }, b.slotNumber ? `Slot ${b.slotNumber}` : '')),
        el('div', { class: 'small text-muted mt-1' }, renderMeta(r))),
      el('button', {
        type: 'button', class: 'btn btn-outline-primary', dataset: { open: b.reference }, 'aria-label': `Open ${b.registrationNumber}`,
        onclick: () => { refInput.value = b.reference; lookup(b.reference); result.scrollIntoView({ behavior: 'smooth', block: 'start' }); },
      }, 'Open'));
  }));
}

/**
 * Today's tabs. Switching is handled here (not by Bootstrap's tab plugin), so the selected tab is a
 * single piece of state that survives refreshes of the lists. ARIA tabs pattern with arrow keys.
 */
let lastSections = [];
function renderTabs(focusSelected = false) {
  const sections = lastSections;
  if (!sections.some((s) => s.id === activeTab)) activeTab = sections[0].id;
  const select = (id) => { activeTab = id; renderTabs(true); };
  const nav = el('div', { class: 'nav nav-tabs card-header-tabs', role: 'tablist', 'aria-label': 'Today' });
  const panes = el('div');
  sections.forEach((s, i) => {
    const id = `today-${s.id}`;
    const on = s.id === activeTab;
    nav.append(el('button', {
      class: `nav-link${on ? ' active' : ''}`, id: `${id}-tab`, type: 'button', role: 'tab', tabindex: on ? '0' : '-1',
      'aria-controls': id, 'aria-selected': String(on), dataset: { tab: s.id },
      onclick: () => select(s.id),
      onkeydown: (e) => {
        const step = { ArrowRight: 1, ArrowLeft: -1 }[e.key];
        if (step) { e.preventDefault(); select(sections[(i + step + sections.length) % sections.length].id); }
      },
    }, s.label, el('span', { class: `badge rounded-pill ms-1 ${s.items.length ? 'text-bg-primary' : 'text-bg-light'}` }, String(s.items.length))));
    panes.append(el('div', { class: 'tab-pane', id, role: 'tabpanel', 'aria-labelledby': `${id}-tab`, tabindex: '0', hidden: !on }, s.body));
  });
  todayCard.replaceChildren(el('div', { class: 'card-header' }, nav), panes);
  if (focusSelected) nav.querySelector('[aria-selected=true]')?.focus();
}
const todayCard = el('div', { class: 'card', dataset: { todayTabs: '' } });

async function loadToday() {
  try {
    const dash = await api.get('/api/admin/dashboard');
    today = dash.today;
    const [confirmed, parked, noShows, occupancy] = await Promise.all([
      api.get('/api/admin/bookings', { query: { status: 'CONFIRMED', from: today, to: today, sort: 'scheduledStart,asc', size: 100 } }),
      api.get('/api/admin/bookings', { query: { status: 'CHECKED_IN', sort: 'scheduledEnd,asc', size: 100 } }),
      api.get('/api/admin/bookings', { query: { status: 'NO_SHOW', from: today, to: today, sort: 'scheduledStart,asc', size: 100 } }),
      api.get('/api/admin/reports/occupancy'),
    ]);
    const overdue = new Map(occupancy.overstaying.map((o) => [o.bookingReference, o]));
    const waits = confirmed.content.filter((r) => r.reassignmentWaitUntil && !r.waitResolvedAt);
    const arrivals = confirmed.content.filter((r) => !waits.includes(r));
    stats.replaceChildren(
      stat('arrivals', 'Expected arrivals', dash.expectedArrivalsToday, 'box-arrow-in-right'),
      stat('parked', 'Parked now', dash.occupancy?.occupied ?? parked.totalElements, 'p-square', 'accent'),
      stat('overstaying', 'Overstaying', dash.overstayingNow, 'alarm', dash.overstayingNow ? 'warning' : ''),
      stat('waits', 'Reassignment waits', dash.activeReassignmentWaits, 'hourglass-split', dash.activeReassignmentWaits ? 'warning' : ''),
      stat('overstay-due', 'Overstay due', dash.outstandingOverstay?.count ?? 0, 'cash-coin', dash.outstandingOverstay?.count ? 'warning' : ''));
    lastSections = ([
      { id: 'arrivals', label: 'Arrivals', items: arrivals,
        body: listRows(arrivals, (r) => `Starts ${time(r.booking.startTime)} · ${r.customerName}`, 'No more confirmed arrivals today.', 'arrivals') },
      { id: 'parked', label: 'Parked', items: parked.content,
        body: listRows(parked.content, (r) => {
          const o = overdue.get(r.booking.reference);
          return o ? el('span', { class: 'text-negative fw-medium', dataset: { overdue: '' } }, `Overstaying since ${time(r.booking.endTime)}`)
            : `Until ${dateTime(r.booking.endTime)}`;
        }, 'No vehicles are parked.', 'parked') },
      { id: 'waits', label: 'Waits', items: waits,
        body: listRows(waits, (r) => `Waiting until ${time(r.reassignmentWaitUntil)} · ${r.customerName}`, 'No reassignment waits.', 'waits') },
      { id: 'no-shows', label: 'No-shows', items: noShows.content,
        body: listRows(noShows.content, (r) => `Was due ${time(r.booking.startTime)} · ${statusInfo('NO_SHOW').label}`, 'No no-shows today.', 'no-shows') },
    ]);
    renderTabs();
    todayBox.replaceChildren(el('h2', { class: 'h5 mb-3' }, `Today · ${today}`), todayCard);
  } catch (err) {
    todayBox.replaceChildren(el('div', { class: 'card' }, errorState(err, loadToday)));
  }
}

async function refreshAll() {
  await Promise.all([loadToday(), reverify()]);
}

window.addEventListener('pagehide', () => scanner?.stop());

const initial = new URLSearchParams(window.location.search).get('ref');
if (initial) { refInput.value = initial; lookup(initial.trim()); }
loadToday();
