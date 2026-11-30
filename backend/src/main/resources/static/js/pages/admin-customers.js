// Admin customers (F4), read-only (the backend has no admin edit/deactivate endpoints):
//   GET /api/admin/customers?q&page&size       -> PageResponse<UserResponse> (name, email or phone)
//   GET /api/admin/customers/{id}/vehicles     -> VehicleResponse[]
//   GET /api/admin/bookings?customerId&size=5  -> the customer's latest bookings
import { api } from '../api.js';
import { bootPortal } from '../shell.js';
import { el, icon, statusBadge, renderRows, renderPagination, skeletonRows, emptyState, errorState } from '../ui.js';
import { date, dateTimeRange } from '../format.js';
import { TYPE_LABEL, adminUrls, detailList, field, input } from '../admin-common.js';

const root = document.querySelector('[data-page-root]');
const params = new URLSearchParams(window.location.search);
let q = params.get('q') || '';
let page = 0;
let selectedId = null;

await bootPortal();

const searchForm = el('form', { class: 'card mb-4', role: 'search', 'aria-label': 'Search customers' },
  el('div', { class: 'card-body' }, el('div', { class: 'row g-3 align-items-end' },
    field('Name, email or phone', input('q', { type: 'search', value: q, maxlength: 100, autocomplete: 'off' }), { col: 'col-md-8' }),
    el('div', { class: 'col-md-4' }, el('button', { type: 'submit', class: 'btn btn-primary w-100' }, icon('search'), 'Search')))));
const tbody = el('tbody', { id: 'customer-rows' });
const pager = el('div', { class: 'card-footer d-flex justify-content-between align-items-center', dataset: { pager: '' } });
const detail = el('div', { dataset: { customerDetail: '' } });
root.replaceChildren(searchForm,
  el('div', { class: 'row g-3' },
    el('div', { class: 'col-xl-7' }, el('div', { class: 'card table-card' },
      el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Customers')),
      el('div', { class: 'table-responsive' }, el('table', { class: 'table table-hover table-stack' },
        el('caption', { class: 'visually-hidden' }, 'Customers'),
        el('thead', {}, el('tr', {}, ['Name', 'Contact', 'Joined', 'Status', 'Actions'].map((h, i) =>
          el('th', { scope: 'col', class: i === 4 ? 'text-end' : null }, i === 4 ? el('span', { class: 'visually-hidden' }, h) : h)))),
        tbody)),
      pager)),
    el('div', { class: 'col-xl-5' }, detail)));

searchForm.addEventListener('submit', (e) => {
  e.preventDefault();
  q = String(new FormData(searchForm).get('q') || '').trim();
  page = 0;
  window.history.replaceState(null, '', q ? `?q=${encodeURIComponent(q)}` : window.location.pathname);
  load();
});

const COLUMNS = [
  { label: 'Name', render: (c) => el('span', { class: 'fw-medium' }, c.name) },
  { label: 'Contact', render: (c) => el('div', {}, el('div', {}, c.email), el('div', { class: 'text-muted small' }, c.phone || '')) },
  { label: 'Joined', render: (c) => date(c.createdAt) },
  { label: 'Status', render: (c) => statusBadge(c.active ? 'ACTIVE' : 'INACTIVE') },
  {
    label: 'Actions', class: 'text-end',
    render: (c) => el('button', {
      type: 'button', class: 'btn btn-ghost btn-sm', dataset: { viewCustomer: c.id }, 'aria-label': `View ${c.name}`,
      'aria-pressed': String(c.id === selectedId), onclick: () => showCustomer(c),
    }, icon('chevron-right'), el('span', { class: 'd-none d-xxl-inline' }, 'View')),
  },
];

async function load() {
  root.setAttribute('aria-busy', 'true');
  tbody.replaceChildren(...skeletonRows(5, 5));
  try {
    const res = await api.get('/api/admin/customers', { query: { q: q || undefined, page, size: 20 } });
    renderRows(tbody, COLUMNS, res.content, {
      empty: emptyState({ icon: 'people', title: q ? 'No matching customers' : 'No customers yet', text: q ? 'Try part of a name, email or phone number.' : 'Customers appear here after they register.' }),
    });
    renderPagination(pager, res, (p) => { page = p; load(); });
    if (res.content.length === 1 && q) showCustomer(res.content[0]);
    else if (!selectedId) detail.replaceChildren(el('div', { class: 'card' }, emptyState({ icon: 'person-vcard', title: 'Select a customer', headingLevel: 2, text: 'Their vehicles and recent bookings appear here.' })));
  } catch (err) {
    tbody.replaceChildren(el('tr', {}, el('td', { colspan: 5, class: 'p-0' }, errorState(err, load))));
  } finally {
    root.setAttribute('aria-busy', 'false');
  }
}

async function showCustomer(c) {
  selectedId = c.id;
  tbody.querySelectorAll('[data-view-customer]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.viewCustomer === String(c.id))));
  const vehiclesBox = el('div', { class: 'card-body' }, el('span', { class: 'skeleton', style: { width: '60%' } }));
  const bookingsBox = el('div', {}, el('div', { class: 'card-body' }, el('span', { class: 'skeleton', style: { width: '60%' } })));
  const title = el('h2', { class: 'card-title', tabindex: '-1' }, c.name);
  detail.replaceChildren(el('div', { class: 'card', dataset: { customer: c.id } },
    el('div', { class: 'card-header' }, title, statusBadge(c.active ? 'ACTIVE' : 'INACTIVE')),
    el('div', { class: 'card-body border-bottom' }, detailList([['Email', c.email], ['Phone', c.phone || '—'], ['Joined', date(c.createdAt)]])),
    el('h3', { class: 'h6 px-3 pt-3 mb-0' }, 'Vehicles'), vehiclesBox,
    el('div', { class: 'd-flex justify-content-between align-items-center px-3 pt-3 border-top' },
      el('h3', { class: 'h6 mb-0' }, 'Recent bookings'),
      el('a', { class: 'small', href: adminUrls.bookings({ customerId: c.id, customer: c.name }), dataset: { allBookings: '' } }, 'All bookings')),
    bookingsBox));
  title.focus();
  try {
    const [vehicles, bookings] = await Promise.all([
      api.get(`/api/admin/customers/${c.id}/vehicles`),
      api.get('/api/admin/bookings', { query: { customerId: c.id, size: 5, sort: 'scheduledStart,desc' } }),
    ]);
    vehiclesBox.replaceChildren(vehicles.length
      ? el('ul', { class: 'list-unstyled mb-0 d-grid gap-2' }, vehicles.map((v) => el('li', { class: 'd-flex align-items-center gap-2 flex-wrap', dataset: { vehicle: v.registrationNumber } },
        el('span', { class: 'vehicle-plate' }, v.registrationNumber), TYPE_LABEL[v.vehicleType],
        v.electric ? el('span', { class: 'status-badge tone-success' }, 'EV') : null,
        v.active ? null : statusBadge('INACTIVE', 'Deactivated'))))
      : el('p', { class: 'text-muted small mb-0' }, 'No vehicles registered.'));
    bookingsBox.replaceChildren(bookings.content.length
      ? el('ul', { class: 'list-group list-group-flush' }, bookings.content.map((r) => el('li', { class: 'list-group-item d-flex justify-content-between align-items-center gap-2 flex-wrap' },
        el('div', {}, el('a', { href: adminUrls.booking(r.booking.reference) }, el('code', {}, r.booking.reference)),
          el('div', { class: 'text-muted small' }, `${r.booking.registrationNumber} · ${dateTimeRange(r.booking.startTime, r.booking.endTime)}`)),
        statusBadge(r.booking.status))))
      : el('p', { class: 'text-muted small px-3 py-3 mb-0' }, 'No bookings yet.'));
  } catch (err) {
    vehiclesBox.replaceChildren(errorState(err, () => showCustomer(c)));
    bookingsBox.replaceChildren();
  }
}

load();
