// Admin operations dashboard (F4a). Read-only; two existing ADMIN endpoints:
//   GET /api/admin/dashboard          -> DashboardResponse (headline tiles, attention counts)
//   GET /api/admin/reports/occupancy  -> OccupancyReportResponse (CAR/BIKE breakdown, overstaying list)
// Headline figures come only from /dashboard and the breakdown/list only from the
// occupancy report, so each figure has a single source. Refresh is manual.
import { bootPortal } from '../shell.js';
import { el, icon, emptyState, skeletonRows, toastError, withButtonLoading } from '../ui.js';
import { api, ApiError } from '../api.js';
import { money, time, dateTime, duration } from '../format.js';
import { loadSlotMap, slotMapCard } from '../slot-map.js';

const root = document.querySelector('[data-dashboard]');
const todayLabel = document.querySelector('[data-today]');
const updatedAt = document.querySelector('[data-updated-at]');
const refreshButton = document.querySelector('[data-action="refresh"]');

const CATEGORY_LABEL = { CAR: 'Cars', BIKE: 'Bikes' };
let loaded = false;
// Kept across re-renders so a refresh does not flash the map away.
const slotMapBox = el('div', { dataset: { slotMapBox: '' }, 'aria-live': 'polite' });
let sequence = 0;

await bootPortal();

/** "Friday, 20 Nov 2026" for the API's facility-local "YYYY-MM-DD". */
function longDate(isoDate) {
  const [y, m, d] = String(isoDate).split('-').map(Number);
  if (!y || !m || !d) return '';
  return new Intl.DateTimeFormat('en-IN', { timeZone: 'UTC', weekday: 'long', day: 'numeric', month: 'short', year: 'numeric' })
    .format(new Date(Date.UTC(y, m - 1, d)));
}

const num = (v) => Number(v ?? 0);

/** Percent text ("30.0%") or "—" when there is no operational capacity (API sends null). */
function percentText(percent) {
  return percent == null ? '—' : `${Number(percent).toFixed(1)}%`;
}

/** Bar tone: occupancy can exceed 100% (vehicles in blocked/inactive slots). */
function occupancyTone(percent) {
  if (percent == null) return '';
  const p = Number(percent);
  if (p >= 100) return 'danger';
  if (p >= 85) return 'warning';
  return '';
}

/** Decorative bar; the numbers next to it carry the meaning for assistive technology. */
function occupancyBar(percent) {
  const tone = occupancyTone(percent);
  const width = percent == null ? 0 : Math.min(100, Math.max(0, Number(percent)));
  return el('div', { class: `occupancy-bar${tone ? ` tone-${tone}` : ''}`, 'aria-hidden': 'true' },
    el('div', { style: { width: `${width}%` } }));
}

function tile({ id, label, value, valueClass, iconName, iconTone, meta, tone, extra }) {
  return el('div', { class: 'col-sm-6 col-xl-3' },
    el('div', { class: `card stat-card h-100${tone ? ` tone-${tone}` : ''}`, dataset: { stat: id } },
      el('div', { class: 'card-body' },
        el('div', { class: 'd-flex justify-content-between align-items-start mb-3' },
          el('h2', { class: 'stat-label mb-0' }, label),
          el('span', { class: `stat-icon${iconTone ? ` ${iconTone}` : ''}` }, icon(iconName))),
        el('div', { class: `stat-value${valueClass ? ` ${valueClass}` : ''}`, dataset: { value: '' } }, value),
        extra || null,
        el('div', { class: 'stat-meta mt-1' }, meta))));
}

function headlineTiles(d) {
  const occ = d.occupancy || {};
  const overstaying = num(d.overstayingNow);
  const net = num(d.netRevenueToday);
  const occTone = occupancyTone(occ.occupancyPercent);
  return el('div', { class: 'row g-3 mb-4' },
    tile({
      id: 'occupancy', label: 'Occupancy', iconName: 'p-square', iconTone: occTone || 'accent', tone: occTone,
      value: `${num(occ.occupied)} / ${num(occ.operationalCapacity)}`,
      extra: el('div', { class: 'mt-2' }, occupancyBar(occ.occupancyPercent)),
      meta: occ.occupancyPercent == null ? 'No operational capacity right now' : `${percentText(occ.occupancyPercent)} of available slots`,
    }),
    tile({
      id: 'arrivals', label: 'Arrivals today', iconName: 'box-arrow-in-right',
      value: String(num(d.expectedArrivalsToday)), meta: 'Confirmed, not yet checked in',
    }),
    tile({
      id: 'overstaying', label: 'Overstaying now', iconName: 'alarm',
      iconTone: overstaying > 0 ? 'warning' : '', tone: overstaying > 0 ? 'warning' : '',
      value: String(overstaying), meta: overstaying > 0 ? 'Past their booked end time' : 'No vehicles overdue',
    }),
    tile({
      id: 'revenue', label: 'Net revenue today', iconName: 'currency-rupee', iconTone: 'accent',
      value: money(net), valueClass: net < 0 ? 'text-negative' : '',
      meta: net < 0 ? 'Refunds exceeded payments today' : 'Payments minus refunds',
    }));
}

function categoryCard(occupancy) {
  const categories = occupancy?.categories || [];
  const card = el('div', { class: 'card h-100', dataset: { section: 'occupancy' } },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Occupancy by vehicle type')));
  const body = el('div', { class: 'card-body' });
  if (categories.length === 0) {
    body.append(emptyState({ icon: 'p-square', title: 'No parking slots', text: 'Slots appear here once they are set up.' }));
  }
  categories.forEach((c) => {
    const details = [`${num(c.totalSlots)} slot${num(c.totalSlots) === 1 ? '' : 's'}`];
    if (num(c.blockedSlots)) details.push(`${num(c.blockedSlots)} blocked`);
    if (num(c.inactiveSlots)) details.push(`${num(c.inactiveSlots)} inactive`);
    body.append(el('div', { class: 'occupancy-row', dataset: { category: c.category } },
      el('div', { class: 'd-flex justify-content-between align-items-baseline gap-2 mb-2' },
        el('h3', { class: 'h6 mb-0' }, CATEGORY_LABEL[c.category] || c.category),
        el('span', { class: 'tabular fw-semibold', dataset: { occupied: '' } },
          `${num(c.occupied)} / ${num(c.operationalCapacity)}`,
          el('span', { class: 'text-muted fw-normal ms-2' }, percentText(c.occupancyPercent)))),
      occupancyBar(c.occupancyPercent),
      el('div', { class: 'text-muted small mt-2' }, details.join(' · '))));
  });
  card.append(body);
  return card;
}

function attentionCard(d) {
  const items = [
    { id: 'overstay-payments', iconName: 'cash-coin', title: 'Overstay payments due', text: 'Pending overstay charges',
      count: num(d.outstandingOverstay?.count), amount: d.outstandingOverstay?.amount, tone: 'warning' },
    { id: 'failed-refunds', iconName: 'arrow-counterclockwise', title: 'Failed refunds', text: 'Awaiting a retry',
      count: num(d.failedRefundsAwaitingRetry?.count), amount: d.failedRefundsAwaitingRetry?.amount, tone: 'danger' },
    { id: 'reassignment-waits', iconName: 'hourglass-split', title: 'Reassignment waits', text: 'Customers waiting for a slot',
      count: num(d.activeReassignmentWaits), tone: 'warning' },
    { id: 'resolved-waits', iconName: 'signpost-split', title: 'Resolved waits', text: 'Slot found, not yet checked in',
      count: num(d.resolvedWaitsNotCheckedIn), tone: 'info' },
  ];
  const open = items.filter((i) => i.count > 0).length;
  return el('div', { class: 'card h-100', dataset: { section: 'attention' } },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Needs attention'),
      el('span', { class: `status-badge tone-${open ? 'warning' : 'success'}`, dataset: { attentionSummary: '' } },
        open ? `${open} open` : 'All clear')),
    el('div', {}, items.map((i) => el('div', { class: 'attention-item', dataset: { attention: i.id, count: String(i.count) } },
      el('span', { class: `stat-icon${i.count ? ` ${i.tone === 'info' ? '' : i.tone}` : ' accent'}` }, icon(i.count ? i.iconName : 'check-lg')),
      el('div', { class: 'min-w-0' },
        el('div', { class: 'fw-medium' }, i.title),
        el('div', { class: 'text-muted small' }, i.text)),
      el('div', { class: 'attention-value' },
        el('div', {}, String(i.count)),
        i.amount !== undefined && i.count ? el('div', { class: 'text-muted small fw-normal' }, money(i.amount)) : null)))));
}

function overstayCard(occupancy) {
  const rows = [...(occupancy?.overstaying || [])]
    .sort((a, b) => num(b.elapsedMinutesOverdue) - num(a.elapsedMinutesOverdue));
  const card = el('div', { class: 'card table-card', dataset: { section: 'overstaying' } },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Overstaying vehicles'),
      rows.length ? el('span', { class: 'status-badge tone-warning' }, `${rows.length} overdue`) : null));
  if (rows.length === 0) {
    card.append(emptyState({ icon: 'check2-circle', title: 'No vehicles overstaying', text: 'Every parked vehicle is within its booked time.' }));
    return card;
  }
  const columns = [
    ['Slot', (r) => el('span', { class: 'fw-semibold' }, r.slotNumber)],
    ['Vehicle', (r) => el('span', { class: 'vehicle-plate' }, r.registrationNumber)],
    ['Booking', (r) => el('code', {}, r.bookingReference)],
    ['Booked until', (r) => dateTime(r.scheduledEnd)],
    ['Overdue by', (r) => el('span', { class: 'text-negative fw-medium' }, duration(r.elapsedMinutesOverdue))],
  ];
  card.append(el('div', { class: 'table-responsive' }, el('table', { class: 'table table-stack' },
    el('caption', { class: 'visually-hidden' }, 'Vehicles still parked after their booked end time'),
    el('thead', {}, el('tr', {}, columns.map(([label]) => el('th', { scope: 'col' }, label)))),
    el('tbody', {}, rows.map((r) => el('tr', { dataset: { overstay: r.bookingReference } },
      columns.map(([label, render]) => el('td', { 'data-label': label }, render(r)))))))));
  return card;
}

function skeleton() {
  const block = (w, h) => el('span', { class: 'skeleton mb-3', style: { width: w, height: h } });
  return [
    el('div', { class: 'row g-3 mb-4' }, [0, 1, 2, 3].map(() => el('div', { class: 'col-sm-6 col-xl-3' },
      el('div', { class: 'card' }, el('div', { class: 'card-body' }, block('50%'), block('35%', '1.75rem')))))),
    el('div', { class: 'row g-3 mb-4' },
      el('div', { class: 'col-lg-7' }, el('div', { class: 'card' }, el('div', { class: 'card-body' }, block('40%'), block('100%'), block('100%')))),
      el('div', { class: 'col-lg-5' }, el('div', { class: 'card' }, el('div', { class: 'card-body' }, block('60%'), block('100%'), block('100%'))))),
    el('div', { class: 'card' }, el('table', { class: 'table mb-0', 'aria-hidden': 'true' }, el('tbody', {}, skeletonRows(5, 2)))),
  ];
}

function render(dashboard, occupancy) {
  if (dashboard.today) todayLabel.textContent = `${longDate(dashboard.today)} · facility time`;
  updatedAt.textContent = `Updated ${time(dashboard.generatedAt)}`;
  updatedAt.dataset.generatedAt = dashboard.generatedAt || '';
  root.replaceChildren(
    headlineTiles(dashboard),
    el('div', { class: 'row g-3 mb-4' },
      el('div', { class: 'col-lg-7' }, categoryCard(occupancy)),
      el('div', { class: 'col-lg-5' }, attentionCard(dashboard))),
    slotMapBox,
    overstayCard(occupancy));
}

/** The slot map loads after the headline figures; a failure here leaves the rest of the dashboard intact. */
async function renderSlotMap(occupancy, mine) {
  if (!slotMapBox.childElementCount) {
    slotMapBox.replaceChildren(el('div', { class: 'card mb-4' }, el('div', { class: 'card-body' },
      el('span', { class: 'skeleton mb-3', style: { width: '30%' } }), el('span', { class: 'skeleton', style: { width: '100%', height: '6rem' } }))));
  }
  try {
    const tiles = await loadSlotMap(occupancy);
    if (mine !== sequence) return;
    slotMapBox.replaceChildren(slotMapCard(tiles));
  } catch (err) {
    if (mine !== sequence) return;
    slotMapBox.replaceChildren(el('div', { class: 'alert alert-warning mb-4', role: 'status', dataset: { slotMapError: '' } },
      'The slot map could not be loaded. ', err instanceof ApiError ? err.message : 'Check your connection and try again.'));
  }
}

async function load() {
  const mine = ++sequence;
  root.setAttribute('aria-busy', 'true');
  if (!loaded) root.replaceChildren(...skeleton());
  try {
    const [dashboard, occupancy] = await Promise.all([
      api.get('/api/admin/dashboard'),
      api.get('/api/admin/reports/occupancy'),
    ]);
    if (mine !== sequence) return;
    render(dashboard, occupancy);
    loaded = true;
    await renderSlotMap(occupancy, mine);
  } catch (err) {
    if (mine !== sequence) return;
    if (loaded) {
      // Keep the last good figures on screen; the timestamp shows how old they are.
      toastError(err, 'The dashboard could not be refreshed.');
    } else {
      root.replaceChildren(el('div', { class: 'card', dataset: { section: 'error' } }, emptyState({
        icon: 'exclamation-triangle', title: 'The dashboard could not be loaded', headingLevel: 2,
        text: err instanceof ApiError ? err.message : 'Check your connection and try again.',
        action: el('button', { type: 'button', class: 'btn btn-outline-primary btn-sm', dataset: { action: 'retry' }, onclick: () => load() },
          icon('arrow-clockwise'), 'Try again'),
      })));
    }
  } finally {
    if (mine === sequence) root.setAttribute('aria-busy', 'false');
  }
}

refreshButton.addEventListener('click', () => withButtonLoading(refreshButton, load, 'Refreshing…'));
load();
