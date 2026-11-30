// Admin bookings (F4).
//   GET  /api/admin/bookings?status&from&to&customerId&q&page&size -> PageResponse<AdminBookingResponse>
//        q = partial booking reference or number plate (case-insensitive)
//   POST /api/admin/bookings {customerId, vehicleId, startTime, endTime} -> hold (BR-23); pay at the counter next
//   GET  /api/admin/refunds?status=FAILED     -> RefundResponse[] awaiting retry (one per payment)
//   POST /api/admin/refunds/{id}/retry {simulatedRefundOutcome}
//   GET  /api/admin/customers?q               -> PageResponse<UserResponse>
//   GET  /api/admin/customers/{id}/vehicles   -> VehicleResponse[]
// Filters live in the URL, so a filtered list can be linked and survives reload.
import { api } from '../api.js';
import { bootPortal } from '../shell.js';
import {
  el, icon, statusBadge, toast, toastError, renderRows, renderPagination, skeletonRows, emptyState, errorState,
  withButtonLoading,
} from '../ui.js';
import { downloadCsv } from '../download.js';
import { money, dateTime, dateTimeRange, toFacilityLocalInput, statusInfo, facilityDate } from '../format.js';
import { adminUrls, field, input, select, formModal, outcomeField } from '../admin-common.js';

const root = document.querySelector('[data-page-root]');
const actions = document.querySelector('[data-page-actions]');
const STATUSES = ['PENDING_PAYMENT', 'CONFIRMED', 'CHECKED_IN', 'COMPLETED', 'CANCELLED', 'PAYMENT_EXPIRED', 'NO_SHOW'];
const params = new URLSearchParams(window.location.search);
const filters = {
  q: params.get('q') || '', status: params.get('status') || '', from: params.get('from') || '', to: params.get('to') || '',
  customerId: params.get('customerId') || '', customer: params.get('customer') || '',
};
let page = Number(params.get('page')) || 0;

await bootPortal();

// ------------------------------------------------------------------ layout
const refundsPanel = el('div', { dataset: { failedRefunds: '' } });
const filterForm = el('form', { class: 'card mb-4', role: 'search', 'aria-label': 'Filter bookings', dataset: { filters: '' } },
  el('div', { class: 'card-body' },
    el('div', { class: 'row g-3 align-items-end' },
      field('Reference or plate', input('q', { type: 'search', value: filters.q, maxlength: 40, autocomplete: 'off', placeholder: 'e.g. KA01AB1234' }), { col: 'col-md-4' }),
      field('Status', select('status', [['', 'All statuses'], ...STATUSES.map((s) => [s, statusInfo(s).label])], filters.status), { col: 'col-md-3' }),
      field('From', input('from', { type: 'date', value: filters.from }), { col: 'col-6 col-md-2' }),
      field('To', input('to', { type: 'date', value: filters.to }), { col: 'col-6 col-md-2' }),
      el('div', { class: 'col-md-1 d-flex gap-2' },
        el('button', { type: 'submit', class: 'btn btn-primary w-100', 'aria-label': 'Apply filters' }, icon('search'))))),
  el('div', { class: 'card-footer d-flex flex-wrap gap-2 align-items-center small', dataset: { activeFilters: '' } }));
const tbody = el('tbody', { id: 'booking-rows' });
const pager = el('div', { class: 'card-footer d-flex justify-content-between align-items-center', dataset: { pager: '' } });
root.replaceChildren(refundsPanel, filterForm,
  el('div', { class: 'card table-card' },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Bookings')),
    el('div', { class: 'table-responsive' }, el('table', { class: 'table table-hover table-stack' },
      el('caption', { class: 'visually-hidden' }, 'Bookings matching the filters'),
      el('thead', {}, el('tr', {}, ['Reference', 'Customer', 'Vehicle', 'Slot', 'Scheduled', 'Amount', 'Status'].map((h) => el('th', { scope: 'col' }, h)))),
      tbody)),
    pager));
actions.append(
  el('button', {
    type: 'button', class: 'btn btn-outline-primary', dataset: { action: 'export-csv' },
    onclick: (e) => withButtonLoading(e.currentTarget, exportCsv, 'Exporting…'),
  }, icon('filetype-csv'), 'Export CSV'),
  el('button', { type: 'button', class: 'btn btn-accent', dataset: { action: 'new-booking' }, onclick: newBooking },
    icon('plus-lg'), 'New booking'));

filterForm.addEventListener('submit', (e) => {
  e.preventDefault();
  const data = new FormData(filterForm);
  for (const k of ['q', 'status', 'from', 'to']) filters[k] = String(data.get(k) || '').trim();
  page = 0;
  load();
});

function syncUrl() {
  const q = Object.fromEntries(Object.entries({ ...filters, page: page || '' }).filter(([, v]) => v !== ''));
  window.history.replaceState(null, '', adminUrls.bookings(q));
}

function renderActiveFilters() {
  const box = filterForm.querySelector('[data-active-filters]');
  const chips = [];
  if (filters.customerId) {
    chips.push(el('span', { class: 'status-badge tone-info', dataset: { customerFilter: filters.customerId } },
      `Customer: ${filters.customer || `#${filters.customerId}`}`,
      el('button', {
        type: 'button', class: 'btn-close btn-close-sm ms-1', style: { fontSize: '0.55rem' }, 'aria-label': 'Remove customer filter',
        onclick: () => { filters.customerId = ''; filters.customer = ''; page = 0; load(); },
      })));
  }
  const any = chips.length || filters.q || filters.status || filters.from || filters.to;
  box.hidden = !any;
  box.replaceChildren(...chips, ...(any ? [el('button', {
    type: 'button', class: 'btn btn-link btn-sm p-0 ms-auto', dataset: { action: 'reset-filters' },
    onclick: () => { Object.keys(filters).forEach((k) => { filters[k] = ''; }); filterForm.reset(); filterForm.querySelectorAll('input').forEach((i) => { i.value = ''; }); page = 0; load(); },
  }, 'Clear all filters')] : []));
}

const COLUMNS = [
  { label: 'Reference', render: (r) => el('a', { href: adminUrls.booking(r.booking.reference), dataset: { bookingLink: r.booking.reference } }, el('code', {}, r.booking.reference)) },
  { label: 'Customer', render: (r) => el('div', {}, el('div', { class: 'fw-medium' }, r.customerName), el('div', { class: 'text-muted small' }, r.customerEmail)) },
  { label: 'Vehicle', render: (r) => el('span', { class: 'vehicle-plate' }, r.booking.registrationNumber) },
  { label: 'Slot', render: (r) => r.booking.slotNumber || el('span', { class: 'text-muted' }, '—') },
  { label: 'Scheduled', render: (r) => dateTimeRange(r.booking.startTime, r.booking.endTime) },
  { label: 'Amount', render: (r) => el('span', { class: 'tabular' }, money(r.booking.price?.total)) },
  { label: 'Status', render: (r) => statusBadge(r.booking.status) },
];

function currentQuery(extra) {
  const query = { sort: 'scheduledStart,desc', ...extra };
  for (const k of ['q', 'status', 'from', 'to', 'customerId']) if (filters[k]) query[k] = filters[k];
  return query;
}

// ------------------------------------------------------------------ CSV export
const EXPORT_PAGE_SIZE = 100;
const EXPORT_MAX_ROWS = 5000;
const CSV_COLUMNS = [
  ['Reference', (r) => r.booking.reference],
  ['Status', (r) => statusInfo(r.booking.status).label],
  ['Customer', (r) => r.customerName],
  ['Customer email', (r) => r.customerEmail],
  ['Vehicle', (r) => r.booking.registrationNumber],
  ['Vehicle type', (r) => r.booking.vehicleType],
  ['Slot', (r) => r.booking.slotNumber || ''],
  ['Start', (r) => dateTime(r.booking.startTime)],
  ['End', (r) => dateTime(r.booking.endTime)],
  ['Amount (INR)', (r) => r.booking.price?.total ?? ''],
  ['Start (ISO, UTC)', (r) => r.booking.startTime],
  ['End (ISO, UTC)', (r) => r.booking.endTime],
];

/** Exports every booking matching the current filters (all pages, not just the visible one). */
async function exportCsv() {
  try {
    const rows = [];
    for (let p = 0; ; p += 1) {
      const res = await api.get('/api/admin/bookings', { query: currentQuery({ page: p, size: EXPORT_PAGE_SIZE }) });
      rows.push(...res.content);
      if (p + 1 >= res.totalPages || rows.length >= EXPORT_MAX_ROWS) break;
    }
    if (!rows.length) { toast('No bookings match the filters, so there is nothing to export.', { tone: 'warning' }); return; }
    downloadCsv(`parkit-bookings-${facilityDate()}.csv`, CSV_COLUMNS, rows.slice(0, EXPORT_MAX_ROWS));
    toast(`Exported ${Math.min(rows.length, EXPORT_MAX_ROWS)} booking${rows.length === 1 ? '' : 's'}.`, { tone: 'success' });
  } catch (err) {
    toastError(err, 'The bookings could not be exported.');
  }
}

async function load() {
  syncUrl();
  renderActiveFilters();
  root.setAttribute('aria-busy', 'true');
  tbody.replaceChildren(...skeletonRows(7, 5));
  const query = currentQuery({ page, size: 20 });
  try {
    const result = await api.get('/api/admin/bookings', { query });
    if (filters.customerId && !filters.customer && result.content[0]) {
      filters.customer = result.content[0].customerName;
      renderActiveFilters();
    }
    renderRows(tbody, COLUMNS, result.content, {
      empty: emptyState({ icon: 'journal-text', title: 'No bookings found', text: 'Try a different reference, plate, status or date range.' }),
    });
    renderPagination(pager, result, (p) => { page = p; load(); });
  } catch (err) {
    tbody.replaceChildren(el('tr', {}, el('td', { colspan: 7, class: 'p-0' }, errorState(err, load))));
  } finally {
    root.setAttribute('aria-busy', 'false');
  }
}

// ------------------------------------------------------------------ failed refunds
async function loadFailedRefunds() {
  try {
    const refunds = await api.get('/api/admin/refunds', { query: { status: 'FAILED' } });
    if (!refunds.length) { refundsPanel.replaceChildren(); return; }
    const tb = el('tbody');
    renderRows(tb, [
      { label: 'Booking', render: (r) => el('a', { href: adminUrls.booking(r.bookingReference) }, el('code', {}, r.bookingReference)) },
      { label: 'Amount', render: (r) => el('span', { class: 'tabular fw-medium' }, money(r.amount)) },
      { label: 'Failed', render: (r) => dateTime(r.completedAt || r.createdAt) },
      { label: 'Reason', render: (r) => r.failureReason || '—' },
      {
        label: 'Actions', class: 'text-end',
        render: (r) => el('button', { type: 'button', class: 'btn btn-outline-primary btn-sm', dataset: { retryRefund: r.refundId }, onclick: () => retryRefund(r) },
          icon('arrow-clockwise'), 'Retry'),
      },
    ], refunds);
    refundsPanel.replaceChildren(el('div', { class: 'card table-card mb-4 border-danger-subtle' },
      el('div', { class: 'card-header' },
        el('h2', { class: 'card-title d-flex align-items-center gap-2' }, icon('exclamation-octagon', 'text-danger'), 'Failed refunds awaiting retry'),
        el('span', { class: 'status-badge tone-danger' }, `${refunds.length} open`)),
      el('div', { class: 'table-responsive' }, el('table', { class: 'table table-stack' },
        el('caption', { class: 'visually-hidden' }, 'Failed refunds awaiting retry'),
        el('thead', {}, el('tr', {}, ['Booking', 'Amount', 'Failed', 'Reason', 'Actions'].map((h, i) =>
          el('th', { scope: 'col', class: i === 4 ? 'text-end' : null }, i === 4 ? el('span', { class: 'visually-hidden' }, h) : h)))),
        tb))));
  } catch {
    refundsPanel.replaceChildren(el('div', { class: 'alert alert-warning', role: 'status' }, 'Failed refunds could not be loaded.'));
  }
}

async function retryRefund(refund) {
  const result = await formModal({
    title: 'Retry refund',
    submitText: 'Retry refund',
    intro: `Retries the full refund of ${money(refund.amount)} for booking ${refund.bookingReference} as a new refund record.`,
    fields: [outcomeField('simulatedRefundOutcome', 'Simulated refund result')],
    onSubmit: (v) => api.post(`/api/admin/refunds/${refund.refundId}/retry`, { simulatedRefundOutcome: v.simulatedRefundOutcome }),
  });
  if (result) {
    toast(result.status === 'SUCCESS' ? 'Refund succeeded.' : 'The refund failed again. You can retry it later.',
      { tone: result.status === 'SUCCESS' ? 'success' : 'warning' });
    loadFailedRefunds();
  }
}

// ------------------------------------------------------------------ new booking (counter)
async function newBooking() {
  const search = input('customerQuery', { type: 'search', placeholder: 'Name, email or phone', autocomplete: 'off' });
  const customer = select('customerId', [['', 'Search for a customer first']], '');
  const vehicle = select('vehicleId', [['', 'Choose a customer first']], '');
  const status = el('div', { class: 'form-text', 'aria-live': 'polite', dataset: { customerStatus: '' } });
  customer.required = true;
  vehicle.required = true;

  async function findCustomers() {
    const q = search.value.trim();
    if (q.length < 2) { status.textContent = 'Type at least 2 characters.'; return; }
    status.textContent = 'Searching…';
    try {
      const res = await api.get('/api/admin/customers', { query: { q, size: 20 } });
      const active = res.content.filter((c) => c.active);
      customer.replaceChildren(el('option', { value: '' }, active.length ? 'Choose a customer' : 'No matching customers'),
        ...active.map((c) => el('option', { value: c.id }, `${c.name} · ${c.email}`)));
      status.textContent = `${active.length} customer${active.length === 1 ? '' : 's'} found.`;
      vehicle.replaceChildren(el('option', { value: '' }, 'Choose a customer first'));
    } catch (err) {
      status.textContent = err.message || 'Search failed.';
    }
  }
  search.addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); findCustomers(); } });
  customer.addEventListener('change', async () => {
    vehicle.replaceChildren(el('option', { value: '' }, 'Loading…'));
    if (!customer.value) { vehicle.replaceChildren(el('option', { value: '' }, 'Choose a customer first')); return; }
    try {
      const list = (await api.get(`/api/admin/customers/${customer.value}/vehicles`)).filter((v) => v.active);
      vehicle.replaceChildren(el('option', { value: '' }, list.length ? 'Choose a vehicle' : 'This customer has no active vehicles'),
        ...list.map((v) => el('option', { value: v.id }, `${v.registrationNumber} · ${v.vehicleType === 'BIKE' ? 'Bike' : 'Car'}`)));
    } catch (err) {
      vehicle.replaceChildren(el('option', { value: '' }, 'Vehicles could not be loaded'));
    }
  });

  const start = new Date(Math.ceil((Date.now() + 3600000) / 900000) * 900000);
  const findButton = el('button', { type: 'button', class: 'btn btn-outline-primary', dataset: { action: 'find-customer' }, onclick: findCustomers }, icon('search'), 'Find');
  const created = await formModal({
    title: 'New counter booking',
    submitText: 'Create booking',
    intro: 'Creates a payment hold for the customer under the normal booking rules. Record the counter payment on the next screen. Times are facility time on the 15-minute grid.',
    fields: [
      el('div', { class: 'col-12' },
        el('label', { class: 'form-label', for: 'nb-search' }, 'Find customer'),
        el('div', { class: 'input-group' }, Object.assign(search, { id: 'nb-search' }), findButton), status),
      field('Customer', customer, { col: 'col-sm-6' }),
      field('Vehicle', vehicle, { col: 'col-sm-6' }),
      field('Start', input('startTime', { type: 'datetime-local', step: 900, required: true, value: toFacilityLocalInput(start) }), { col: 'col-sm-6' }),
      field('End', input('endTime', { type: 'datetime-local', step: 900, required: true, value: toFacilityLocalInput(new Date(start.getTime() + 2 * 3600000)) }), { col: 'col-sm-6' }),
    ],
    validate: (v) => {
      const errors = {};
      if (!v.customerId) errors.customerId = 'Choose a customer.';
      if (!v.vehicleId) errors.vehicleId = 'Choose a vehicle.';
      if (!v.startTime) errors.startTime = 'Start time is required.';
      if (!v.endTime) errors.endTime = 'End time is required.';
      else if (v.startTime && v.endTime <= v.startTime) errors.endTime = 'End time must be after start time.';
      return errors;
    },
    onSubmit: (v) => api.post('/api/admin/bookings', {
      customerId: Number(v.customerId), vehicleId: Number(v.vehicleId), startTime: v.startTime, endTime: v.endTime,
    }),
  });
  if (created) {
    window.location.assign(adminUrls.booking(created.booking.reference));
  }
}

load();
loadFailedRefunds();
