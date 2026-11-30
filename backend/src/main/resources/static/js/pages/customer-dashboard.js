// Customer dashboard (F2). Read-only summary from existing endpoints:
//   GET /api/bookings/hold                                   -> BookingResponse | 204
//   GET /api/bookings?status=UPCOMING&sort=scheduledStart,asc -> PageResponse<BookingResponse>
//   GET /api/bookings?status=ACTIVE                           -> PageResponse<BookingResponse> (checked in)
//   GET /api/vehicles                                         -> VehicleResponse[]
// The booking flow itself (quote, hold, payment, QR) is built in F3.
import { api } from '../api.js';
import { bootPortal } from '../shell.js';
import { el, icon, statusBadge, emptyState, errorState, skeletonRows } from '../ui.js';
import { money, time, dateTimeRange, countdown, FACILITY_ZONE } from '../format.js';

const root = document.querySelector('[data-dashboard]');
root.removeAttribute('aria-live');
let holdTimer = null;

const user = await bootPortal();
document.querySelector('[data-user-first-name]').textContent = `, ${user.name.trim().split(/\s+/)[0]}`;

function dayParts(instant) {
  const d = new Date(instant);
  const fmt = (o) => new Intl.DateTimeFormat('en-IN', { timeZone: FACILITY_ZONE, ...o }).format(d);
  return { day: fmt({ day: 'numeric' }), month: fmt({ month: 'short' }) };
}

function statTile(label, value, iconName, meta, accent = false) {
  return el('div', { class: 'col-sm-4' }, el('div', { class: 'card stat-card h-100' }, el('div', { class: 'card-body' },
    el('div', { class: 'd-flex justify-content-between align-items-start mb-3' },
      el('span', { class: 'stat-label' }, label),
      el('span', { class: `stat-icon${accent ? ' accent' : ''}` }, icon(iconName))),
    el('div', { class: 'stat-value', dataset: { stat: label } }, String(value)),
    el('div', { class: 'stat-meta' }, meta))));
}

function holdCard(hold) {
  const remaining = el('span', { class: 'hold-countdown', role: 'timer', 'aria-live': 'off' });
  const expiresAt = new Date(hold.holdExpiresAt).getTime();
  const tick = () => {
    const ms = expiresAt - Date.now();
    remaining.textContent = countdown(ms);
    if (ms <= 0) {
      clearInterval(holdTimer);
      holdTimer = null;
      setTimeout(load, 1500); // the server releases expired holds; refresh the summary
    }
  };
  tick();
  holdTimer = setInterval(tick, 1000);
  return el('div', { class: 'card hold-card mb-4', dataset: { hold: hold.reference } }, el('div', { class: 'card-body d-flex flex-wrap align-items-center gap-3' },
    el('span', { class: 'stat-icon warning' }, icon('hourglass-split')),
    el('div', { class: 'flex-grow-1' },
      el('h2', { class: 'h6 mb-1' }, 'Your slot is on hold — complete payment to confirm'),
      el('div', { class: 'text-muted small' },
        `${hold.registrationNumber} · ${dateTimeRange(hold.startTime, hold.endTime)} · ${money(hold.price?.total)}`)),
    el('div', { class: 'text-end' }, remaining, el('div', { class: 'text-muted small' }, 'left to pay')),
    el('a', { class: 'btn btn-primary', href: `/customer/pay.html?ref=${encodeURIComponent(hold.reference)}` },
      'Complete payment', icon('arrow-right'))));
}

function parkedCard(booking) {
  return el('div', { class: 'card parked-card mb-4' }, el('div', { class: 'card-body d-flex flex-wrap align-items-center gap-3' },
    el('span', { class: 'stat-icon accent' }, icon('p-circle')),
    el('div', { class: 'flex-grow-1' },
      el('h2', { class: 'h6 mb-1' }, `You are parked in slot ${booking.slotNumber}`),
      el('div', { class: 'text-muted small' },
        `${booking.registrationNumber} · checked in ${time(booking.actualCheckIn)} · booked until ${time(booking.endTime)}`)),
    statusBadge(booking.status)));
}

function upcomingList(page) {
  const card = el('div', { class: 'card h-100' },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Upcoming bookings'),
      page.totalElements > 0 ? el('a', { class: 'small', href: '/customer/bookings.html' }, 'View all') : null));
  if (page.content.length === 0) {
    card.append(emptyState({
      icon: 'calendar-plus', title: 'No upcoming bookings',
      text: 'Reserve a slot ahead of time and it will appear here.',
      action: el('a', { class: 'btn btn-accent btn-sm', href: '/customer/book.html' }, icon('plus-lg'), 'Book parking'),
    }));
    return card;
  }
  card.append(el('div', {}, page.content.map((b) => {
    const { day, month } = dayParts(b.startTime);
    return el('div', { class: 'booking-row', dataset: { booking: b.reference } },
      el('div', { class: 'booking-date', 'aria-hidden': 'true' }, el('span', { class: 'day' }, day), el('span', { class: 'month' }, month)),
      el('div', { class: 'flex-grow-1 min-w-0' },
        el('div', { class: 'fw-medium' }, dateTimeRange(b.startTime, b.endTime)),
        el('div', { class: 'text-muted small d-flex flex-wrap gap-2 align-items-center mt-1' },
          el('span', { class: 'vehicle-plate' }, b.registrationNumber),
          b.slotNumber ? el('span', {}, `Slot ${b.slotNumber}`) : null,
          el('a', { href: `/customer/booking.html?ref=${encodeURIComponent(b.reference)}` }, el('code', {}, b.reference)))),
      statusBadge(b.status));
  })));
  return card;
}

function quickActions(vehicleCount) {
  const action = (href, iconName, title, text, accent) => el('a', { class: 'quick-action list-group-item list-group-item-action py-3', href },
    el('span', { class: `stat-icon${accent ? ' accent' : ''}` }, icon(iconName)),
    el('span', {}, el('span', { class: 'd-block fw-medium' }, title), el('span', { class: 'd-block text-muted small' }, text)),
    icon('chevron-right'));
  return el('div', { class: 'card h-100' },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Quick actions')),
    el('div', { class: 'list-group list-group-flush' },
      action('/customer/book.html', 'plus-circle', 'Book parking', 'Get a quote and reserve a slot', true),
      action('/customer/vehicles.html', 'car-front', 'Manage vehicles',
        vehicleCount === 0 ? 'Add a vehicle before booking' : `${vehicleCount} active vehicle${vehicleCount === 1 ? '' : 's'}`),
      action('/customer/bookings.html', 'calendar-check', 'My bookings', 'History, receipts and cancellations'),
      action('/customer/profile.html', 'person', 'Profile & password', 'Update your details')));
}

function loading() {
  root.setAttribute('aria-busy', 'true');
  root.replaceChildren(
    el('div', { class: 'row g-3 mb-4' }, [0, 1, 2].map(() => el('div', { class: 'col-sm-4' },
      el('div', { class: 'card' }, el('div', { class: 'card-body' },
        el('span', { class: 'skeleton mb-3', style: { width: '50%' } }), el('span', { class: 'skeleton', style: { width: '30%', height: '1.75rem' } })))))),
    el('div', { class: 'card' }, el('table', { class: 'table mb-0', 'aria-hidden': 'true' }, el('tbody', {}, skeletonRows(3, 3)))));
}

async function load() {
  if (holdTimer) { clearInterval(holdTimer); holdTimer = null; }
  loading();
  try {
    const [hold, upcoming, active, vehicles] = await Promise.all([
      api.get('/api/bookings/hold'),
      api.get('/api/bookings', { query: { status: 'UPCOMING', sort: 'scheduledStart,asc', size: 3 } }),
      api.get('/api/bookings', { query: { status: 'ACTIVE', size: 5 } }),
      api.get('/api/vehicles'),
    ]);
    const activeVehicles = vehicles.filter((v) => v.active).length;

    const parts = [];
    if (hold) parts.push(holdCard(hold));
    active.content.forEach((b) => parts.push(parkedCard(b)));
    if (activeVehicles === 0) {
      parts.push(el('div', { class: 'alert alert-info d-flex flex-wrap align-items-center gap-2 mb-4', role: 'status' },
        icon('info-circle-fill'), el('span', { class: 'flex-grow-1' }, 'Add your vehicle to start booking parking.'),
        el('a', { class: 'btn btn-primary btn-sm', href: '/customer/vehicles.html?add=1' }, icon('plus-lg'), 'Add vehicle')));
    }
    parts.push(el('div', { class: 'row g-3 mb-4' },
      statTile('Upcoming', upcoming.totalElements, 'calendar-event', 'Confirmed bookings'),
      statTile('Parked now', active.totalElements, 'p-square', active.totalElements ? 'Checked in' : 'Not parked', true),
      statTile('Vehicles', activeVehicles, 'car-front', 'Active vehicles')));
    parts.push(el('div', { class: 'row g-3' },
      el('div', { class: 'col-lg-7' }, upcomingList(upcoming)),
      el('div', { class: 'col-lg-5' }, quickActions(activeVehicles))));
    root.replaceChildren(...parts);
  } catch (err) {
    root.replaceChildren(el('div', { class: 'card' }, errorState(err, load)));
  } finally {
    root.setAttribute('aria-busy', 'false');
  }
}

load();
