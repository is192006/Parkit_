// My bookings (F3).
//   GET /api/bookings?status=&page=&size=  -> PageResponse<BookingResponse>
//   status = BookingHistoryFilter: ALL (confirmed history), UPCOMING (CONFIRMED),
//            ACTIVE (CHECKED_IN), COMPLETED, CANCELLED, NO_SHOW, ABANDONED (unpaid holds).
//   Default server order: scheduledStart, newest first. Pages are 0-based.
// The filter and page are kept in the URL (?status=&page=) so Back/refresh keep them.
import { api } from '../api.js';
import { bootPortal } from '../shell.js';
import {
  el, icon, statusBadge, renderRows, renderPagination, skeletonRows, emptyState, errorState,
} from '../ui.js';
import { money, dateTimeRange } from '../format.js';
import { urls, renderHoldBanner } from '../booking-common.js';

const PAGE_SIZE = 10;
const FILTERS = [
  ['ALL', 'All'], ['UPCOMING', 'Upcoming'], ['ACTIVE', 'Parked now'], ['COMPLETED', 'Completed'],
  ['CANCELLED', 'Cancelled'], ['NO_SHOW', 'No-show'], ['ABANDONED', 'Unpaid holds'],
];
const EMPTY = {
  ALL: ['No bookings yet', 'Your confirmed bookings will appear here.'],
  UPCOMING: ['No upcoming bookings', 'Confirmed bookings that have not started yet appear here.'],
  ACTIVE: ['You are not parked right now', 'Bookings you have checked in to appear here.'],
  COMPLETED: ['No completed stays', 'Finished stays appear here after check-out.'],
  CANCELLED: ['No cancelled bookings', 'Cancelled bookings and their refunds appear here.'],
  NO_SHOW: ['No missed bookings', 'Bookings you did not arrive for appear here.'],
  ABANDONED: ['No unpaid holds', 'Holds that expired or were released without payment appear here.'],
};

const rows = document.getElementById('booking-rows');
const pager = document.querySelector('[data-pagination]');
const filterBar = document.querySelector('[data-filters]');
const caption = document.querySelector('[data-caption]');
const params = new URLSearchParams(window.location.search);
let status = FILTERS.some(([v]) => v === params.get('status')) ? params.get('status') : 'ALL';
let page = Math.max(0, Number.parseInt(params.get('page') || '0', 10) || 0);

await bootPortal();

const COLUMNS = [
  { label: 'Reference', render: (b) => el('a', { href: urls.details(b.reference), class: 'fw-medium' }, el('code', {}, b.reference)) },
  { label: 'When', render: (b) => dateTimeRange(b.startTime, b.endTime) },
  { label: 'Vehicle', render: (b) => el('span', { class: 'vehicle-plate' }, b.registrationNumber) },
  { label: 'Slot', render: (b) => b.slotNumber || '—' },
  { label: 'Amount', class: 'text-end tabular', render: (b) => money(b.price?.total) },
  {
    label: 'Status',
    render: (b) => (b.recordType === 'ABANDONED_PAYMENT' ? statusBadge('ABANDONED_PAYMENT', b.status === 'CANCELLED' ? 'Released' : 'Hold expired')
      : statusBadge(b.status)),
  },
  {
    label: 'Open', class: 'text-end',
    render: (b) => el('a', { class: 'btn btn-ghost btn-sm', href: urls.details(b.reference), 'aria-label': `Open booking ${b.reference}` }, icon('chevron-right')),
  },
];

function renderFilters() {
  filterBar.replaceChildren(...FILTERS.map(([value, label]) => el('button', {
    type: 'button', class: 'btn btn-outline-primary', 'aria-pressed': String(value === status), dataset: { filter: value },
    onclick: () => { if (value !== status) { status = value; page = 0; load(); } },
  }, label)));
}

function syncUrl() {
  const q = new URLSearchParams();
  if (status !== 'ALL') q.set('status', status);
  if (page > 0) q.set('page', String(page));
  const qs = q.toString();
  window.history.replaceState(null, '', qs ? `?${qs}` : window.location.pathname);
}

async function load() {
  renderFilters();
  syncUrl();
  const label = FILTERS.find(([v]) => v === status)[1];
  caption.textContent = `Your bookings: ${label}`;
  rows.replaceChildren(...skeletonRows(COLUMNS.length, 4));
  pager.replaceChildren();
  try {
    const result = await api.get('/api/bookings', { query: { status, page, size: PAGE_SIZE } });
    if (result.content.length === 0 && page > 0 && result.totalPages > 0) {
      page = result.totalPages - 1; // e.g. a stale ?page= beyond the end
      load();
      return;
    }
    const [title, text] = EMPTY[status];
    renderRows(rows, COLUMNS, result.content, {
      empty: emptyState({
        icon: 'calendar-x', title, text, headingLevel: 2,
        action: status === 'ALL' || status === 'UPCOMING'
          ? el('a', { class: 'btn btn-accent btn-sm', href: urls.book() }, icon('plus-lg'), 'Book parking') : null,
      }),
    });
    rows.querySelectorAll('tr').forEach((tr, i) => {
      const b = result.content[i];
      if (b) tr.dataset.booking = b.reference;
    });
    renderPagination(pager, { page: result.page, totalPages: result.totalPages, totalElements: result.totalElements }, (p) => {
      page = p;
      load();
      document.getElementById('main').focus();
    });
  } catch (err) {
    rows.replaceChildren(el('tr', {}, el('td', { colspan: COLUMNS.length, class: 'table-empty-cell p-0' }, errorState(err, load))));
  }
}

renderHoldBanner(document.querySelector('[data-hold-banner]'));
load();
