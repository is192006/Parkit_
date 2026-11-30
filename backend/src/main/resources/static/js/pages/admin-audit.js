// Admin audit log (F6), read-only. Existing ADMIN endpoint:
//   GET /api/admin/audit-logs?actorType&actorUserId&entityType&entityId&action&from&to&page&size
//       -> PageResponse<AuditLogResponse>, newest first; action/entityType match exactly; size <= 100.
// Details are arbitrary JSON written by the server; they are shown as text only (never as HTML).
import { api, ApiError } from '../api.js';
import { bootPortal } from '../shell.js';
import {
  el, icon, renderRows, renderPagination, skeletonRows, emptyState, errorState, clearFieldErrors, showFieldErrors,
} from '../ui.js';
import { dateTime, enumLabel } from '../format.js';
import { adminUrls, field, input, select, detailList } from '../admin-common.js';

// The actions and entity types the server records (AuditService).
const ACTIONS = ['SLOT_CREATED', 'SLOT_UPDATED', 'SLOT_STATUS_CHANGED', 'SLOT_BLOCK_CREATED', 'SLOT_BLOCK_CANCELLED',
  'RATE_UPDATED', 'FACILITY_SETTINGS_UPDATED', 'ADMIN_BOOKING_CREATED', 'COUNTER_PAYMENT_RECORDED', 'HOLD_EXPIRED',
  'CHECK_IN', 'CHECK_OUT', 'BOOKING_REASSIGNED', 'REASSIGNMENT_WAIT_STARTED', 'REASSIGNMENT_WAIT_RESOLVED',
  'NO_SHOW_MARKED', 'OVERSTAY_ASSESSED', 'OVERSTAY_COLLECTED', 'BOOKING_CANCELLED', 'REFUND_ISSUED', 'REFUND_RETRIED'];
const ENTITIES = ['BOOKING', 'REFUND', 'PARKING_SLOT', 'SLOT_BLOCK', 'PARKING_RATE', 'FACILITY_SETTINGS'];
const FILTERS = ['actorType', 'actorUserId', 'action', 'entityType', 'entityId', 'from', 'to'];

const root = document.querySelector('[data-page-root]');
const params = new URLSearchParams(window.location.search);
const filters = Object.fromEntries(FILTERS.map((k) => [k, params.get(k) || '']));
let page = Number(params.get('page')) || 0;

await bootPortal();

const form = el('form', { class: 'card mb-4', novalidate: true, role: 'search', 'aria-label': 'Filter the audit log', dataset: { auditFilters: '' } },
  el('div', { class: 'card-body' }, el('div', { class: 'row g-3 align-items-end' },
    field('Actor', select('actorType', [['', 'Anyone'], ['USER', 'People (admins and customers)'], ['SYSTEM', 'System (scheduler)']], filters.actorType), { col: 'col-md-4' }),
    field('Actor user ID', input('actorUserId', { type: 'number', min: 1, step: 1, inputmode: 'numeric', value: filters.actorUserId, placeholder: 'Any' }),
      { col: 'col-6 col-md-2', help: 'Or select a name in the list.' }),
    field('Action', select('action', [['', 'All actions'], ...ACTIONS.map((a) => [a, enumLabel(a)])], filters.action), { col: 'col-6 col-md-3' }),
    field('Entity', select('entityType', [['', 'All entities'], ...ENTITIES.map((e) => [e, enumLabel(e)])], filters.entityType), { col: 'col-6 col-md-3' }),
    field('Entity ID', input('entityId', { type: 'number', min: 1, step: 1, inputmode: 'numeric', value: filters.entityId, placeholder: 'Any' }), { col: 'col-6 col-md-2' }),
    field('From', input('from', { type: 'date', value: filters.from }), { col: 'col-6 col-md-3' }),
    field('To', input('to', { type: 'date', value: filters.to }), { col: 'col-6 col-md-3' }),
    el('div', { class: 'col-md-4 d-flex gap-2' },
      el('button', { type: 'submit', class: 'btn btn-primary flex-grow-1' }, icon('funnel'), 'Apply'),
      el('button', { type: 'button', class: 'btn btn-outline-primary', dataset: { action: 'reset-audit' }, onclick: reset }, 'Clear')))));
const tbody = el('tbody', { id: 'audit-rows' });
const pager = el('div', { class: 'card-footer d-flex justify-content-between align-items-center', dataset: { pager: '' } });
const detail = el('div', { dataset: { auditDetail: '' } });
root.replaceChildren(form,
  el('div', { class: 'row g-3' },
    el('div', { class: 'col-xl-8' }, el('div', { class: 'card table-card' },
      el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Entries'), el('span', { class: 'text-muted small' }, 'Newest first')),
      el('div', { class: 'table-responsive' }, el('table', { class: 'table table-hover table-stack' },
        el('caption', { class: 'visually-hidden' }, 'Audit log entries, newest first'),
        el('thead', {}, el('tr', {}, ['Time', 'Actor', 'Action', 'Entity', 'Details'].map((h, i) =>
          el('th', { scope: 'col', class: i === 4 ? 'text-end' : null }, i === 4 ? el('span', { class: 'visually-hidden' }, h) : h)))),
        tbody)),
      pager)),
    el('div', { class: 'col-xl-4' }, detail)));
showDetailPlaceholder();

function showDetailPlaceholder() {
  detail.replaceChildren(el('div', { class: 'card' }, emptyState({ icon: 'shield-check', title: 'Select an entry', headingLevel: 2, text: 'Its full, read-only details appear here.' })));
}

function syncUrl() {
  const q = new URLSearchParams(Object.entries({ ...filters, page: page || '' }).filter(([, v]) => v !== ''));
  window.history.replaceState(null, '', q.toString() ? `?${q}` : window.location.pathname);
}

function reset() {
  FILTERS.forEach((k) => { filters[k] = ''; });
  form.querySelectorAll('input').forEach((i) => { i.value = ''; });
  form.querySelectorAll('select').forEach((s) => { s.value = ''; });
  clearFieldErrors(form);
  page = 0;
  load();
}

form.addEventListener('submit', (e) => {
  e.preventDefault();
  clearFieldErrors(form);
  const data = new FormData(form);
  const next = Object.fromEntries(FILTERS.map((k) => [k, String(data.get(k) || '').trim()]));
  const errors = {};
  for (const k of ['actorUserId', 'entityId']) if (next[k] && !/^[1-9]\d*$/.test(next[k])) errors[k] = 'Enter a whole number, or leave it empty.';
  if (next.from && next.to && next.to < next.from) errors.to = 'The end date must not be before the start date.';
  if (Object.keys(errors).length) { showFieldErrors(form, { fieldErrors: errors, isValidation: true }); return; }
  Object.assign(filters, next);
  page = 0;
  load();
});

function actorCell(e) {
  if (e.actorType === 'SYSTEM') return el('span', { class: 'status-badge tone-neutral' }, 'System');
  if (!e.actorUserId) return el('span', { class: 'text-muted' }, 'Unknown');
  return el('div', {},
    el('button', {
      type: 'button', class: 'btn btn-link p-0 text-start', dataset: { filterActor: e.actorUserId },
      'aria-label': `Show only entries by ${e.actorName || `user ${e.actorUserId}`}`,
      onclick: () => {
        filters.actorType = 'USER'; filters.actorUserId = String(e.actorUserId); page = 0;
        form.elements.actorType.value = 'USER'; form.elements.actorUserId.value = String(e.actorUserId);
        load();
      },
    }, e.actorName || `User #${e.actorUserId}`),
    el('div', { class: 'text-muted small' }, e.actorEmail || ''));
}

function bookingRef(e) {
  const ref = e.details && typeof e.details.reference === 'string' ? e.details.reference : null;
  return ref && /^[A-Za-z0-9_-]{1,64}$/.test(ref) ? ref : null;
}

const COLUMNS = [
  { label: 'Time', render: (e) => el('span', { class: 'text-nowrap' }, dateTime(e.createdAt)) },
  { label: 'Actor', render: actorCell },
  { label: 'Action', render: (e) => el('span', { class: 'fw-medium', dataset: { auditAction: e.action } }, enumLabel(e.action)) },
  { label: 'Entity', render: (e) => el('span', {}, enumLabel(e.entityType), e.entityId != null ? el('span', { class: 'text-muted' }, ` #${e.entityId}`) : null) },
  {
    label: 'Details', class: 'text-end',
    render: (e) => el('button', { type: 'button', class: 'btn btn-ghost btn-sm', dataset: { viewAudit: e.id }, 'aria-label': `Details of entry ${e.id}`, onclick: () => showDetail(e) },
      icon('eye'), el('span', { class: 'd-none d-xxl-inline' }, 'View')),
  },
];

/** Any JSON value as readable text (objects pretty-printed); always rendered with textContent. */
function valueText(v) {
  if (v == null) return '—';
  if (typeof v === 'object') return JSON.stringify(v, null, 2);
  return String(v);
}

function showDetail(e) {
  const ref = bookingRef(e);
  const entries = Object.entries(e.details || {});
  const title = el('h2', { class: 'card-title', tabindex: '-1' }, enumLabel(e.action));
  detail.replaceChildren(el('div', { class: 'card', dataset: { auditEntry: e.id } },
    el('div', { class: 'card-header' }, title, el('span', { class: 'text-muted small' }, `#${e.id}`)),
    el('div', { class: 'card-body' },
      detailList([
        ['When', dateTime(e.createdAt)],
        ['Actor', e.actorType === 'SYSTEM' ? 'System (scheduler)' : `${e.actorName || 'Unknown'}${e.actorEmail ? ` · ${e.actorEmail}` : ''}`],
        ['Entity', `${enumLabel(e.entityType)}${e.entityId != null ? ` #${e.entityId}` : ''}`],
      ]),
      el('h3', { class: 'h6 mt-4 mb-2' }, 'Recorded details'),
      entries.length
        ? el('dl', { class: 'audit-details mb-0' }, entries.map(([k, v]) => [el('dt', {}, k), el('dd', {}, el('pre', { class: 'mb-0' }, valueText(v)))]))
        : el('p', { class: 'text-muted small mb-0' }, 'No extra details.'),
      ref ? el('a', { class: 'd-inline-block mt-3 small', href: adminUrls.booking(ref) }, 'Open booking ', el('code', {}, ref)) : null)));
  title.focus();
}

async function load() {
  syncUrl();
  root.setAttribute('aria-busy', 'true');
  tbody.replaceChildren(...skeletonRows(5, 5));
  const query = { page, size: 20 };
  for (const k of FILTERS) if (filters[k]) query[k] = filters[k];
  try {
    const res = await api.get('/api/admin/audit-logs', { query });
    renderRows(tbody, COLUMNS, res.content, {
      empty: emptyState({ icon: 'shield-check', title: 'No matching entries', text: 'Try fewer filters or a wider date range.' }),
    });
    renderPagination(pager, res, (p) => { page = p; load(); });
  } catch (err) {
    if (err instanceof ApiError && (err.status === 400 || err.status === 422)) {
      showFieldErrors(form, err);
      tbody.replaceChildren();
    } else {
      tbody.replaceChildren(el('tr', {}, el('td', { colspan: 5, class: 'p-0' }, errorState(err, load))));
    }
  } finally {
    root.setAttribute('aria-busy', 'false');
  }
}

load();
