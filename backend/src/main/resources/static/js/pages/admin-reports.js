// Admin reports (F6). Existing ADMIN endpoints, read-only:
//   GET /api/admin/reports/occupancy            -> OccupancyReportResponse (now; BR-24)
//   GET /api/admin/reports/revenue?from&to      -> RevenueReportResponse (facility-local dates, inclusive,
//                                                  at most 366 days; BR-25)
// Revenue figures are the server's: only SUCCESSFUL payments and refunds count, each in the period of its
// own completion; netRevenue is the server's value. Pending and failed payments are shown apart as
// "not revenue". Charts: one axis, a validated palette, legend + direct labels + table view, and a
// tooltip on hover/focus of every mark.
import { api, ApiError } from '../api.js';
import { bootPortal } from '../shell.js';
import { el, icon, emptyState, errorState, withButtonLoading, clearFieldErrors, showFieldErrors } from '../ui.js';
import { money, time, dateTime, duration, facilityDate } from '../format.js';
import { TYPE_LABEL, adminUrls, field, input } from '../admin-common.js';
import { downloadCsv } from '../download.js';

const root = document.querySelector('[data-page-root]');
const actions = document.querySelector('[data-page-actions]');
// Validated (light surface) with the dataviz palette checker: lightness, chroma, CVD and contrast pass.
// Inactive is a neutral remainder, always labelled and listed in the table.
const SLOT_STATES = [
  { key: 'occupied', label: 'Occupied', color: '#2563EB' },
  { key: 'available', label: 'Available', color: '#059669' },
  { key: 'blocked', label: 'Blocked', color: '#7C3AED' },
  { key: 'inactive', label: 'Inactive', color: '#CBD5E1' },
];
const MONEY_IN = '#2563EB';
const MONEY_OUT = '#D97706';
const MAX_DAYS = 366;
/** Money paid out, as a negative figure; nothing paid out stays a plain ₹0.00. */
const outMoney = (amount) => (Number(amount) > 0 ? `−${money(amount)}` : money(amount));

await bootPortal();

// ------------------------------------------------------------------ tooltip (one, shared)
const tip = el('div', { class: 'chart-tooltip', role: 'tooltip', id: 'chart-tooltip', hidden: true });
document.body.append(tip);
// A shown tooltip belongs to a position on screen; any resize or scroll invalidates it.
['resize', 'scroll'].forEach((ev) => window.addEventListener(ev, () => { tip.hidden = true; }, { passive: true }));
// Dismissable without moving focus or the pointer (WCAG 1.4.13).
document.addEventListener('keydown', (e) => { if (e.key === 'Escape') tip.hidden = true; });
function bindTip(node, text) {
  node.setAttribute('tabindex', '0');
  node.setAttribute('aria-label', text);
  node.dataset.tip = text;
  const show = () => {
    tip.textContent = text;
    tip.hidden = false;
    const r = node.getBoundingClientRect();
    const t = tip.getBoundingClientRect();
    tip.style.left = `${Math.max(8, Math.min(window.innerWidth - t.width - 8, r.left + r.width / 2 - t.width / 2))}px`;
    tip.style.top = `${Math.max(8, r.top - t.height - 8) + window.scrollY}px`;
  };
  const hide = () => { tip.hidden = true; };
  node.addEventListener('mouseenter', show);
  node.addEventListener('focus', show);
  node.addEventListener('mouseleave', hide);
  node.addEventListener('blur', hide);
  return node;
}

function legend(items) {
  return el('ul', { class: 'chart-legend', 'aria-label': 'Legend' }, items.map((i) =>
    el('li', {}, el('span', { class: 'legend-swatch', style: { background: i.color }, 'aria-hidden': 'true' }), i.label)));
}

function statTile(id, label, value, meta, { iconName, tone, valueClass } = {}) {
  return el('div', { class: 'col' }, el('div', { class: `card stat-card h-100${tone ? ` tone-${tone}` : ''}`, dataset: { stat: id } },
    el('div', { class: 'card-body' },
      el('div', { class: 'd-flex justify-content-between align-items-start mb-2' },
        el('h3', { class: 'stat-label mb-0' }, label), iconName ? el('span', { class: `stat-icon${tone ? ` ${tone}` : ''}` }, icon(iconName)) : null),
      el('div', { class: `stat-value${valueClass ? ` ${valueClass}` : ''}`, dataset: { value: '' } }, value),
      meta ? el('div', { class: 'stat-meta mt-1' }, meta) : null)));
}

function csvButton(id, onclick) {
  return el('button', { type: 'button', class: 'btn btn-outline-primary btn-sm', dataset: { export: id }, onclick },
    icon('filetype-csv'), 'Export CSV');
}

// ------------------------------------------------------------------ occupancy
function exportOccupancy(report, all, totals) {
  const total = report.total || {};
  const rows = [
    ...all.map(({ c, counts }) => ({ type: TYPE_LABEL[c.category] || c.category, c, available: counts.available })),
    { type: 'All', c: total, available: totals.available ?? 0 },
  ];
  const stamp = facilityDate(report.generatedAt);
  downloadCsv(`parkit-occupancy-${stamp}.csv`, [
    ['Type', (r) => r.type],
    ['Total slots', (r) => r.c.totalSlots ?? 0],
    ['Occupied', (r) => r.c.occupied ?? 0],
    ['Available', (r) => r.available],
    ['Blocked', (r) => r.c.blockedSlots ?? 0],
    ['Inactive', (r) => r.c.inactiveSlots ?? 0],
    ['In service', (r) => r.c.operationalCapacity ?? 0],
    ['Occupancy %', (r) => (r.c.occupancyPercent == null ? '' : Number(r.c.occupancyPercent).toFixed(1))],
    ['As of', () => dateTime(report.generatedAt)],
  ], rows);
}

function slotCounts(c, occupiedSlots) {
  // Vehicles parked in a blocked/inactive slot are "outside capacity" (BR-24); the bar shows slots.
  const outside = occupiedSlots.filter((s) => s.category === c.category && s.outsideCapacity).length;
  const occupiedInCapacity = Math.max(0, Number(c.occupied) - outside);
  return {
    occupied: occupiedInCapacity,
    available: Math.max(0, Number(c.operationalCapacity) - occupiedInCapacity),
    blocked: Number(c.blockedSlots),
    inactive: Number(c.inactiveSlots),
    outside,
  };
}

function segmentedBar(label, counts, total) {
  const bar = el('div', { class: 'seg-bar', role: 'group', 'aria-label': `${label}: ${SLOT_STATES.map((s) => `${counts[s.key]} ${s.label.toLowerCase()}`).join(', ')}` });
  if (!total) {
    bar.append(el('div', { class: 'seg-empty' }, 'No slots'));
    return bar;
  }
  SLOT_STATES.forEach((s) => {
    const n = counts[s.key];
    if (!n) return;
    const seg = el('div', { class: 'seg', style: { flexGrow: String(n), background: s.color }, dataset: { segment: s.key } },
      n / total >= 0.12 ? el('span', { class: `seg-label${s.key === 'inactive' ? ' dark' : ''}` }, String(n)) : null);
    bar.append(bindTip(seg, `${label} · ${s.label}: ${n} of ${total} slots (${Math.round((n / total) * 100)}%)`));
  });
  return bar;
}

function occupancySection(report) {
  const categories = report.categories || [];
  const total = report.total || {};
  const all = categories.map((c) => ({ c, counts: slotCounts(c, report.occupiedSlots || []) }));
  const totals = all.reduce((acc, { counts }) => {
    for (const k of Object.keys(counts)) acc[k] = (acc[k] || 0) + counts[k];
    return acc;
  }, {});
  const pct = (p) => (p == null ? '—' : `${Number(p).toFixed(1)}%`);

  const rows = all.map(({ c, counts }) => el('div', { class: 'occ-chart-row', dataset: { category: c.category } },
    el('div', { class: 'occ-chart-head' },
      el('span', { class: 'fw-semibold' }, TYPE_LABEL[c.category] || c.category),
      el('span', { class: 'text-muted small' }, `${pct(c.occupancyPercent)} occupied · ${c.totalSlots} slots`)),
    segmentedBar(TYPE_LABEL[c.category] || c.category, counts, Number(c.totalSlots)),
    counts.outside ? el('div', { class: 'small text-muted mt-1' }, icon('exclamation-triangle'), ` ${counts.outside} vehicle${counts.outside === 1 ? '' : 's'} parked in a blocked or inactive slot`) : null));

  const table = el('table', { class: 'table table-sm mb-0 table-stack', dataset: { occupancyTable: '' } },
    el('caption', { class: 'visually-hidden' }, 'Slots by vehicle type and state'),
    el('thead', {}, el('tr', {}, ['Type', 'Total', 'Occupied', 'Available', 'Blocked', 'Inactive', 'Occupancy'].map((h) => el('th', { scope: 'col' }, h)))),
    el('tbody', {}, all.map(({ c, counts }) => el('tr', {},
      el('td', { 'data-label': 'Type' }, TYPE_LABEL[c.category] || c.category),
      ...[c.totalSlots, c.occupied, counts.available, c.blockedSlots, c.inactiveSlots].map((v, i) =>
        el('td', { 'data-label': ['Total', 'Occupied', 'Available', 'Blocked', 'Inactive'][i], class: 'tabular' }, String(v))),
      el('td', { 'data-label': 'Occupancy', class: 'tabular' }, pct(c.occupancyPercent))))),
    el('tfoot', {}, el('tr', { class: 'fw-semibold' },
      el('td', { 'data-label': 'Type' }, 'All'),
      ...[total.totalSlots, total.occupied, totals.available ?? 0, total.blockedSlots, total.inactiveSlots].map((v, i) =>
        el('td', { 'data-label': ['Total', 'Occupied', 'Available', 'Blocked', 'Inactive'][i], class: 'tabular' }, String(v ?? 0))),
      el('td', { 'data-label': 'Occupancy', class: 'tabular' }, pct(total.occupancyPercent)))));

  const over = [...(report.overstaying || [])].sort((a, b) => b.elapsedMinutesOverdue - a.elapsedMinutesOverdue);
  const overCard = el('div', { class: 'card table-card', dataset: { section: 'report-overstaying' } },
    el('div', { class: 'card-header' }, el('h3', { class: 'card-title' }, 'Overstaying vehicles'),
      over.length ? el('span', { class: 'status-badge tone-warning' }, `${over.length} overdue`) : null),
    over.length ? el('div', { class: 'table-responsive' }, el('table', { class: 'table table-stack' },
      el('caption', { class: 'visually-hidden' }, 'Vehicles parked past their booked end'),
      el('thead', {}, el('tr', {}, ['Slot', 'Vehicle', 'Booking', 'Booked until', 'Overdue by'].map((h) => el('th', { scope: 'col' }, h)))),
      el('tbody', {}, over.map((o) => el('tr', {},
        el('td', { 'data-label': 'Slot', class: 'fw-semibold' }, o.slotNumber),
        el('td', { 'data-label': 'Vehicle' }, el('span', { class: 'vehicle-plate' }, o.registrationNumber)),
        el('td', { 'data-label': 'Booking' }, el('a', { href: adminUrls.booking(o.bookingReference) }, el('code', {}, o.bookingReference))),
        el('td', { 'data-label': 'Booked until' }, dateTime(o.scheduledEnd)),
        el('td', { 'data-label': 'Overdue by' }, el('span', { class: 'text-negative fw-medium' }, duration(o.elapsedMinutesOverdue))))))))
      : emptyState({ icon: 'check2-circle', title: 'No vehicles overstaying', headingLevel: 4 }));

  return el('section', { class: 'mb-5', 'aria-labelledby': 'occ-title', dataset: { section: 'occupancy' } },
    el('div', { class: 'd-flex flex-wrap justify-content-between align-items-end gap-2 mb-3' },
      el('h2', { class: 'h4 mb-0', id: 'occ-title' }, 'Occupancy now'),
      el('span', { class: 'updated-at', dataset: { occGenerated: '' } }, `As of ${time(report.generatedAt)}`)),
    el('div', { class: 'row row-cols-2 row-cols-md-4 g-3 mb-4' },
      statTile('occ-total', 'Total slots', String(total.totalSlots ?? 0), `${total.operationalCapacity ?? 0} in service`, { iconName: 'p-square' }),
      statTile('occ-occupied', 'Occupied', String(total.occupied ?? 0), `${pct(total.occupancyPercent)} of capacity`, { iconName: 'car-front', tone: Number(total.occupancyPercent) >= 100 ? 'danger' : '' }),
      statTile('occ-available', 'Available', String(totals.available ?? 0), 'Free, in-service slots', { iconName: 'check2-circle', tone: 'accent' }),
      statTile('occ-overstaying', 'Overstaying', String(over.length), over.length ? 'Past their booked end' : 'None overdue', { iconName: 'alarm', tone: over.length ? 'warning' : '' })),
    el('div', { class: 'row g-3 mb-4' },
      el('div', { class: 'col-xl-7' }, el('div', { class: 'card h-100' },
        el('div', { class: 'card-header' }, el('h3', { class: 'card-title' }, 'Slots by vehicle type')),
        el('div', { class: 'card-body' }, legend(SLOT_STATES), el('div', { class: 'mt-3' }, rows)))),
      el('div', { class: 'col-xl-5' }, el('div', { class: 'card h-100 table-card' },
        el('div', { class: 'card-header' }, el('h3', { class: 'card-title' }, 'Table view'),
          csvButton('occupancy', () => exportOccupancy(report, all, totals))),
        el('div', { class: 'table-responsive' }, table)))),
    overCard);
}

// ------------------------------------------------------------------ revenue
const utc = (iso) => { const [y, m, d] = iso.split('-').map(Number); return Date.UTC(y, m - 1, d); };
const addDays = (iso, days) => new Date(utc(iso) + days * 86400000).toISOString().slice(0, 10);
const dayCount = (from, to) => Math.round((utc(to) - utc(from)) / 86400000) + 1;
function presets(today) {
  return [
    ['today', 'Today', today, today],
    ['7d', 'Last 7 days', addDays(today, -6), today],
    ['30d', 'Last 30 days', addDays(today, -29), today],
    ['month', 'This month', `${today.slice(0, 8)}01`, today],
  ];
}

function breakdownChart(r) {
  const bars = [
    { key: 'booking', label: 'Booking payments', a: r.bookingPayments, color: MONEY_IN },
    { key: 'overstay', label: 'Overstay collected', a: r.overstayPayments, color: MONEY_IN },
    { key: 'refunds', label: 'Refunds', a: r.refunds, color: MONEY_OUT, out: true },
  ];
  const max = Math.max(...bars.map((b) => Number(b.a.amount)), 0);
  return el('div', { class: 'hbar-chart', dataset: { revenueChart: '' } },
    legend([{ label: 'Money in', color: MONEY_IN }, { label: 'Money out', color: MONEY_OUT }]),
    bars.map((b) => {
      const amount = Number(b.a.amount);
      const width = max > 0 ? Math.max(amount > 0 ? 1 : 0, (amount / max) * 100) : 0;
      const text = `${b.label}: ${b.out ? outMoney(amount) : money(amount)} (${b.a.count} ${b.out ? 'refund' : 'payment'}${b.a.count === 1 ? '' : 's'})`;
      return el('div', { class: 'hbar-row', dataset: { bar: b.key } },
        el('div', { class: 'hbar-label' }, b.label),
        el('div', { class: 'hbar-track' }, bindTip(el('div', { class: 'hbar', style: { width: `${width}%`, background: b.color } }), text)),
        el('div', { class: 'hbar-value tabular' }, b.out ? outMoney(amount) : money(amount)));
    }));
}

function exportRevenue(r) {
  const row = (item, a, sign = 1) => ({ item, count: a?.count ?? '', amount: a ? (sign * Number(a.amount)).toFixed(2) : '' });
  downloadCsv(`parkit-revenue-${r.from}-to-${r.to}.csv`, [
    ['Period from', () => r.from],
    ['Period to', () => r.to],
    ['Item', (x) => x.item],
    ['Count', (x) => x.count],
    ['Amount (INR)', (x) => x.amount],
  ], [
    row('Booking payments', r.bookingPayments),
    row('Overstay collected', r.overstayPayments),
    row('Refunds', r.refunds, -1),
    { item: 'Net revenue', count: '', amount: Number(r.netRevenue).toFixed(2) },
    row('Pending payments (not revenue)', r.pendingPayments),
    row('Failed payments (not revenue)', r.failedPayments),
  ]);
}

function revenueResult(r) {
  const net = Number(r.netRevenue);
  const amountRow = (label, a, { out = false, cls } = {}) => el('tr', { class: cls || null },
    el('td', { 'data-label': 'Item' }, label),
    el('td', { 'data-label': 'Count', class: 'tabular' }, a ? String(a.count) : ''),
    el('td', { 'data-label': 'Amount', class: 'tabular text-end' }, a ? (out ? outMoney(a.amount) : money(a.amount)) : ''));
  return el('div', { dataset: { revenueResult: `${r.from}..${r.to}` } },
    el('div', { class: 'row row-cols-2 row-cols-md-4 g-3 mb-4' },
      statTile('rev-booking', 'Booking payments', money(r.bookingPayments.amount), `${r.bookingPayments.count} successful`, { iconName: 'credit-card' }),
      statTile('rev-overstay', 'Overstay collected', money(r.overstayPayments.amount), `${r.overstayPayments.count} collected`, { iconName: 'cash-coin' }),
      statTile('rev-refunds', 'Refunds', outMoney(r.refunds.amount), `${r.refunds.count} successful`, { iconName: 'arrow-counterclockwise' }),
      statTile('rev-net', 'Net revenue', money(net), net < 0 ? 'Refunds exceeded payments' : 'Payments minus refunds',
        { iconName: 'currency-rupee', tone: 'accent', valueClass: net < 0 ? 'text-negative' : '' })),
    el('div', { class: 'row g-3' },
      el('div', { class: 'col-xl-7' }, el('div', { class: 'card h-100' },
        el('div', { class: 'card-header' }, el('h3', { class: 'card-title' }, 'Breakdown')),
        el('div', { class: 'card-body' }, breakdownChart(r)))),
      el('div', { class: 'col-xl-5' }, el('div', { class: 'card h-100 table-card' },
        el('div', { class: 'card-header' }, el('h3', { class: 'card-title' }, 'Table view'), csvButton('revenue', () => exportRevenue(r))),
        el('div', { class: 'table-responsive' }, el('table', { class: 'table table-sm table-stack mb-0', dataset: { revenueTable: '' } },
          el('caption', { class: 'visually-hidden' }, 'Revenue for the selected period'),
          el('thead', {}, el('tr', {}, el('th', { scope: 'col' }, 'Item'), el('th', { scope: 'col' }, 'Count'), el('th', { scope: 'col', class: 'text-end' }, 'Amount'))),
          el('tbody', {},
            amountRow('Booking payments', r.bookingPayments),
            amountRow('Overstay collected', r.overstayPayments),
            amountRow('Refunds', r.refunds, { out: true })),
          el('tfoot', {}, el('tr', { class: 'fw-semibold' },
            el('td', { 'data-label': 'Item' }, 'Net revenue'), el('td', { 'data-label': 'Count' }, ''),
            el('td', { 'data-label': 'Amount', class: `tabular text-end${net < 0 ? ' text-negative' : ''}`, dataset: { net: '' } }, money(net))))))))),
    el('div', { class: 'card mt-3', dataset: { notRevenue: '' } },
      el('div', { class: 'card-header' }, el('h3', { class: 'card-title' }, 'Not counted as revenue')),
      el('div', { class: 'card-body' },
        el('p', { class: 'text-muted small' }, 'Only successful payments and refunds are revenue. These are shown for follow-up only.'),
        el('ul', { class: 'list-unstyled mb-0 d-grid gap-2' },
          el('li', { class: 'd-flex justify-content-between gap-3', dataset: { pending: '' } }, el('span', {}, 'Pending payments in period'), el('span', { class: 'tabular' }, `${r.pendingPayments.count} · ${money(r.pendingPayments.amount)}`)),
          el('li', { class: 'd-flex justify-content-between gap-3', dataset: { failed: '' } }, el('span', {}, 'Failed payments in period'), el('span', { class: 'tabular' }, `${r.failedPayments.count} · ${money(r.failedPayments.amount)}`)),
          el('li', { class: 'd-flex justify-content-between gap-3', dataset: { failedRefunds: '' } },
            el('span', {}, 'Failed refunds awaiting retry (now, any period) ', el('a', { href: adminUrls.bookings(), class: 'small' }, 'Retry')),
            el('span', { class: 'tabular' }, `${r.outstandingFailedRefunds.count} · ${money(r.outstandingFailedRefunds.amount)}`))))));
}

function revenueSection() {
  const params = new URLSearchParams(window.location.search);
  const today = facilityDate();
  let from = params.get('from') || addDays(today, -29);
  let to = params.get('to') || today;
  const out = el('div', { 'aria-live': 'polite' });
  const fromInput = input('from', { type: 'date', value: from, required: true, max: today });
  const toInput = input('to', { type: 'date', value: to, required: true, max: today });
  const form = el('form', { class: 'card mb-4', novalidate: true, role: 'search', 'aria-label': 'Revenue period', dataset: { revenueForm: '' } },
    el('div', { class: 'card-body' },
      el('div', { class: 'd-flex flex-wrap gap-2 mb-3', role: 'group', 'aria-label': 'Quick periods' },
        presets(today).map(([id, label, f, t]) => el('button', {
          type: 'button', class: 'btn btn-outline-primary btn-sm', dataset: { preset: id },
          onclick: () => { fromInput.value = f; toInput.value = t; form.requestSubmit(); },
        }, label))),
      el('div', { class: 'row g-3 align-items-end' },
        field('From', fromInput, { col: 'col-6 col-md-4' }),
        field('To', toInput, { col: 'col-6 col-md-4' }),
        el('div', { class: 'col-md-4' }, el('button', { type: 'submit', class: 'btn btn-primary w-100' }, icon('bar-chart-line'), 'Show revenue')))));

  async function load() {
    out.setAttribute('aria-busy', 'true');
    try {
      const r = await api.get('/api/admin/reports/revenue', { query: { from, to } });
      out.replaceChildren(revenueResult(r));
    } catch (err) {
      if (err instanceof ApiError && err.status === 422) {
        showFieldErrors(form, err);
        out.replaceChildren();
      } else {
        out.replaceChildren(el('div', { class: 'card' }, errorState(err, load)));
      }
    } finally {
      out.setAttribute('aria-busy', 'false');
    }
  }

  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    clearFieldErrors(form);
    const f = fromInput.value;
    const t = toInput.value;
    const errors = {};
    if (!f) errors.from = 'Choose a start date.';
    if (!t) errors.to = 'Choose an end date.';
    if (f && t && t < f) errors.to = 'The end date must not be before the start date.';
    else if (f && t && dayCount(f, t) > MAX_DAYS) errors.to = `Choose at most ${MAX_DAYS} days.`;
    if (Object.keys(errors).length) { showFieldErrors(form, { fieldErrors: errors, isValidation: true }); return; }
    from = f;
    to = t;
    window.history.replaceState(null, '', `?from=${from}&to=${to}`);
    const btn = e.submitter && e.submitter.type === 'submit' ? e.submitter : form.querySelector('[type=submit]');
    await withButtonLoading(btn, load, 'Loading…');
  });

  load();
  return el('section', { 'aria-labelledby': 'rev-title', dataset: { section: 'revenue' } },
    el('h2', { class: 'h4 mb-1', id: 'rev-title' }, 'Revenue'),
    el('p', { class: 'text-muted mb-3' }, 'Facility dates, inclusive. Payments and refunds count in the period they completed.'),
    form, out);
}

// ------------------------------------------------------------------ page
const occBox = el('div', { 'aria-live': 'polite' });
async function loadOccupancy() {
  occBox.setAttribute('aria-busy', 'true');
  try {
    occBox.replaceChildren(occupancySection(await api.get('/api/admin/reports/occupancy')));
  } catch (err) {
    occBox.replaceChildren(el('div', { class: 'card mb-5' }, errorState(err, loadOccupancy)));
  } finally {
    occBox.setAttribute('aria-busy', 'false');
  }
}
actions.append(el('button', { type: 'button', class: 'btn btn-outline-primary', dataset: { action: 'refresh-occupancy' },
  onclick: (e) => withButtonLoading(e.currentTarget, loadOccupancy, 'Refreshing…') }, icon('arrow-clockwise'), 'Refresh occupancy'));
root.replaceChildren(occBox, revenueSection());
root.setAttribute('aria-busy', 'false');
loadOccupancy();
