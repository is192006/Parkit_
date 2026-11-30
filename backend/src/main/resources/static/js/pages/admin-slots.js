// Admin slots (F4). Existing ADMIN endpoints:
//   GET  /api/admin/slots?page&size&sort        -> PageResponse<SlotResponse>
//   POST /api/admin/slots {slotNumber, sortOrder, vehicleType}   (also used, one by one, by bulk add)
//   PUT  /api/admin/slots/{id} {slotNumber, sortOrder, vehicleType, operationalStatus}
//   GET  /api/admin/slots/{id}/blocks           -> SlotBlockResponse[]
//   POST /api/admin/slots/{id}/blocks {startTime, endTime, reason} (facility-local)
//   POST /api/admin/blocks/{id}/cancel
// The server enforces every rule (unique numbers, category changes, block conflicts).
import { api } from '../api.js';
import { bootPortal } from '../shell.js';
import {
  el, icon, statusBadge, toast, toastError, confirmDialog, renderRows, renderPagination, skeletonRows,
  emptyState, errorState, withButtonLoading,
} from '../ui.js';
import { dateTime, toFacilityLocalInput } from '../format.js';
import { TYPE_LABEL, field, input, select, formModal } from '../admin-common.js';

const root = document.querySelector('[data-page-root]');
const actions = document.querySelector('[data-page-actions]');
const PAGE_SIZE = 50;
let page = 0;
let current = null;      // PageResponse<SlotResponse>
let selected = null;     // SlotResponse whose blocks are shown

await bootPortal();

const tbody = el('tbody', { id: 'slot-rows' });
const pager = el('div', { class: 'card-footer d-flex justify-content-between align-items-center', dataset: { pager: '' } });
const blocksPanel = el('div', { dataset: { blocksPanel: '' } });
root.replaceChildren(
  el('div', { class: 'card table-card mb-4' },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'All slots')),
    el('div', { class: 'table-responsive' }, el('table', { class: 'table table-hover table-stack' },
      el('caption', { class: 'visually-hidden' }, 'Parking slots'),
      el('thead', {}, el('tr', {}, ['Slot', 'Type', 'Order', 'Status', 'Actions'].map((h, i) =>
        el('th', { scope: 'col', class: i === 4 ? 'text-end' : null }, i === 4 ? el('span', { class: 'visually-hidden' }, h) : h)))),
      tbody)),
    pager),
  blocksPanel);
actions.append(
  el('button', { type: 'button', class: 'btn btn-outline-primary', dataset: { action: 'add-slot' }, onclick: () => openSlotForm(null) },
    icon('plus-lg'), 'Add one slot'),
  el('button', { type: 'button', class: 'btn btn-accent', dataset: { action: 'bulk-add-slots' }, onclick: () => openBulkForm() },
    icon('grid-3x3-gap'), 'Add slots in bulk'));

const COLUMNS = [
  { label: 'Slot', render: (s) => el('span', { class: 'fw-semibold' }, s.slotNumber) },
  { label: 'Type', render: (s) => el('span', { class: 'd-inline-flex align-items-center gap-2' }, icon(s.vehicleType === 'BIKE' ? 'bicycle' : 'car-front'), TYPE_LABEL[s.vehicleType]) },
  { label: 'Order', render: (s) => el('span', { class: 'tabular' }, String(s.sortOrder)) },
  { label: 'Status', render: (s) => statusBadge(s.operationalStatus) },
  {
    label: 'Actions', class: 'text-end',
    render: (s) => el('div', { class: 'd-inline-flex gap-1' },
      el('button', { type: 'button', class: 'btn btn-ghost btn-sm', dataset: { edit: s.slotNumber }, 'aria-label': `Edit slot ${s.slotNumber}`, onclick: () => openSlotForm(s) },
        icon('pencil'), el('span', { class: 'd-none d-xl-inline' }, 'Edit')),
      el('button', { type: 'button', class: 'btn btn-ghost btn-sm', dataset: { blocks: s.slotNumber }, 'aria-label': `Blocks for slot ${s.slotNumber}`, onclick: () => showBlocks(s) },
        icon('cone-striped'), el('span', { class: 'd-none d-xl-inline' }, 'Blocks'))),
  },
];

async function load() {
  root.setAttribute('aria-busy', 'true');
  if (!current) tbody.replaceChildren(...skeletonRows(5, 5));
  try {
    current = await api.get('/api/admin/slots', { query: { page, size: PAGE_SIZE, sort: 'sortOrder,asc' } });
    renderRows(tbody, COLUMNS, current.content, {
      empty: emptyState({
        icon: 'p-square', title: 'No slots yet',
        text: 'Set up the facility’s parking spaces once. Customers then book on their own and a free slot is assigned automatically.',
        action: el('button', { type: 'button', class: 'btn btn-accent btn-sm', dataset: { action: 'setup-slots' }, onclick: () => openBulkForm() },
          icon('grid-3x3-gap'), 'Set up parking spaces'),
      }),
    });
    renderPagination(pager, current, (p) => { page = p; load(); });
  } catch (err) {
    tbody.replaceChildren(el('tr', {}, el('td', { colspan: 5, class: 'p-0' }, errorState(err, load))));
  } finally {
    root.setAttribute('aria-busy', 'false');
  }
}

/** Sort orders are unique across all slots: suggest one above the highest (not just this page's). */
async function nextSortOrder() {
  try {
    const top = await api.get('/api/admin/slots', { query: { page: 0, size: 1, sort: 'sortOrder,desc' } });
    return (top.content[0]?.sortOrder ?? 0) + 1;
  } catch {
    return '';
  }
}

async function openSlotForm(slot) {
  const editing = Boolean(slot);
  const suggestedOrder = editing ? slot.sortOrder : await nextSortOrder();
  const saved = await formModal({
    title: editing ? `Edit slot ${slot.slotNumber}` : 'Add slot',
    submitText: editing ? 'Save changes' : 'Add slot',
    fields: [
      field('Slot number', input('slotNumber', { maxlength: 20, required: true, value: slot?.slotNumber ?? '', autocomplete: 'off' }), { col: 'col-sm-6' }),
      field('Sort order', input('sortOrder', { type: 'number', min: 1, step: 1, required: true, value: suggestedOrder }),
        { col: 'col-sm-6', help: 'Lower numbers are allocated first.' }),
      field('Vehicle type', select('vehicleType', [['CAR', 'Car'], ['BIKE', 'Bike']], slot?.vehicleType ?? 'CAR'), { col: 'col-sm-6' }),
      editing ? field('Status', select('operationalStatus', [['ACTIVE', 'Active'], ['INACTIVE', 'Inactive']], slot.operationalStatus),
        { col: 'col-sm-6', help: 'Inactive slots are never allocated. Use a block for temporary maintenance.' }) : null,
    ],
    validate: (v) => {
      const errors = {};
      if (!v.slotNumber) errors.slotNumber = 'Slot number is required.';
      if (!/^[1-9]\d*$/.test(v.sortOrder)) errors.sortOrder = 'Enter a whole number of 1 or more.';
      return errors;
    },
    onSubmit: (v) => {
      const body = { slotNumber: v.slotNumber, sortOrder: Number(v.sortOrder), vehicleType: v.vehicleType };
      return editing ? api.put(`/api/admin/slots/${slot.id}`, { ...body, operationalStatus: v.operationalStatus })
        : api.post('/api/admin/slots', body);
    },
  });
  if (saved) {
    toast(`Slot ${saved.slotNumber} ${editing ? 'updated' : 'added'}.`, { tone: 'success' });
    // A new slot usually has the highest sort order, so show the last page where it lands.
    if (!editing && current) page = Math.floor(current.totalElements / PAGE_SIZE);
    await load();
    if (selected?.id === saved.id) showBlocks(saved);
  }
}

// ------------------------------------------------------------------ bulk add

const PREFIX = { CAR: 'C', BIKE: 'B' };
const BULK_MAX = 200;

/** Every slot (all pages), to continue numbering and sort order after the existing ones. */
async function allSlots() {
  const out = [];
  for (let p = 0; ; p += 1) {
    const res = await api.get('/api/admin/slots', { query: { page: p, size: 500, sort: 'sortOrder,asc' } });
    out.push(...res.content);
    if (p + 1 >= res.totalPages) return out;
  }
}

/** Next free numbers for a prefix: C-01, C-02… continuing after the highest existing C-nn. */
function nextNumbers(existing, prefix, count) {
  const taken = new Set(existing.map((s) => s.slotNumber.toUpperCase()));
  const re = new RegExp(`^${prefix}-(\\d+)$`, 'i');
  let n = Math.max(0, ...existing.map((s) => Number(re.exec(s.slotNumber)?.[1] ?? 0)));
  const width = String(n + count).length < 2 ? 2 : String(n + count).length;
  const out = [];
  while (out.length < count) {
    n += 1;
    const num = `${prefix}-${String(n).padStart(width, '0')}`;
    if (!taken.has(num)) out.push(num);
  }
  return out;
}

async function openBulkForm() {
  const empty = !current || current.totalElements === 0;
  const count = (name, label, value) => field(label,
    input(name, { type: 'number', min: 0, max: BULK_MAX, step: 1, value, inputmode: 'numeric' }),
    { col: 'col-sm-6', help: `Numbered ${PREFIX[name === 'cars' ? 'CAR' : 'BIKE']}-01, ${PREFIX[name === 'cars' ? 'CAR' : 'BIKE']}-02, …` });
  let created = 0;
  const done = await formModal({
    title: empty ? 'Set up parking spaces' : 'Add slots in bulk',
    submitText: 'Create slots',
    intro: 'Enter how many parking spaces the facility has. This is a one-time setup: customers then book by '
      + 'themselves and the system assigns a free slot automatically. New slots are added after any existing ones.',
    fields: [count('cars', 'Car spaces', empty ? 20 : 0), count('bikes', 'Bike spaces', empty ? 10 : 0)],
    validate: (v) => {
      const errors = {};
      for (const k of ['cars', 'bikes']) {
        if (!/^\d+$/.test(v[k] || '0') || Number(v[k] || 0) > BULK_MAX) errors[k] = `Enter a whole number from 0 to ${BULK_MAX}.`;
      }
      if (!errors.cars && !errors.bikes && Number(v.cars || 0) + Number(v.bikes || 0) === 0) errors.cars = 'Enter at least one space.';
      return errors;
    },
    onSubmit: async (v) => {
      const existing = await allSlots();
      let order = Math.max(0, ...existing.map((s) => s.sortOrder));
      const plan = [
        ...nextNumbers(existing, PREFIX.CAR, Number(v.cars || 0)).map((n) => [n, 'CAR']),
        ...nextNumbers(existing, PREFIX.BIKE, Number(v.bikes || 0)).map((n) => [n, 'BIKE']),
      ];
      for (const [slotNumber, vehicleType] of plan) {
        order += 1;
        await api.post('/api/admin/slots', { slotNumber, sortOrder: order, vehicleType });
        created += 1;
      }
      return created;
    },
  });
  if (done) toast(`${done} slot${done === 1 ? '' : 's'} created.`, { tone: 'success' });
  else if (created) toast(`${created} slot${created === 1 ? '' : 's'} created before an error.`, { tone: 'warning' });
  page = 0;
  await load();
}

// ------------------------------------------------------------------ blocks

function blockState(b) {
  if (b.cancelledAt) return ['Cancelled', 'neutral'];
  const now = Date.now();
  if (new Date(b.endTime).getTime() <= now) return ['Ended', 'neutral'];
  if (new Date(b.startTime).getTime() > now) return ['Scheduled', 'info'];
  return ['In effect', 'violet'];
}

async function showBlocks(slot) {
  selected = slot;
  blocksPanel.setAttribute('aria-busy', 'true');
  const body = el('div', {}, el('table', { class: 'table mb-0', 'aria-hidden': 'true' }, el('tbody', {}, skeletonRows(4, 2))));
  const card = el('div', { class: 'card table-card', dataset: { slotBlocks: slot.slotNumber } },
    el('div', { class: 'card-header' },
      el('h2', { class: 'card-title', tabindex: '-1' }, `Blocks for slot ${slot.slotNumber}`),
      el('button', { type: 'button', class: 'btn btn-outline-primary btn-sm', dataset: { action: 'add-block' }, onclick: () => openBlockForm(slot) },
        icon('cone-striped'), 'Block slot')),
    body);
  blocksPanel.replaceChildren(card);
  card.querySelector('h2').focus();
  try {
    const blocks = await api.get(`/api/admin/slots/${slot.id}/blocks`);
    const tb = el('tbody');
    renderRows(tb, [
      { label: 'From', render: (b) => dateTime(b.startTime) },
      { label: 'Until', render: (b) => dateTime(b.endTime) },
      { label: 'Reason', render: (b) => b.reason },
      { label: 'Status', render: (b) => { const [label, tone] = blockState(b); return el('span', { class: `status-badge tone-${tone}`, dataset: { blockState: label } }, label); } },
      {
        label: 'Actions', class: 'text-end',
        render: (b) => (!b.cancelledAt && new Date(b.endTime).getTime() > Date.now()
          ? el('button', { type: 'button', class: 'btn btn-ghost btn-sm text-danger', dataset: { cancelBlock: b.id }, onclick: (e) => cancelBlock(b, e.currentTarget) },
            icon('x-circle'), 'Cancel block')
          : el('span', { class: 'text-muted small' }, '—')),
      },
    ], [...blocks].sort((a, b) => new Date(b.startTime) - new Date(a.startTime)), {
      empty: emptyState({ icon: 'cone-striped', title: 'No blocks', text: 'Block this slot to take it out of allocation for maintenance.' }),
    });
    body.replaceChildren(el('div', { class: 'table-responsive' }, el('table', { class: 'table table-stack' },
      el('caption', { class: 'visually-hidden' }, `Blocks for slot ${slot.slotNumber}`),
      el('thead', {}, el('tr', {}, ['From', 'Until', 'Reason', 'Status', 'Actions'].map((h, i) =>
        el('th', { scope: 'col', class: i === 4 ? 'text-end' : null }, i === 4 ? el('span', { class: 'visually-hidden' }, h) : h)))),
      tb)));
  } catch (err) {
    body.replaceChildren(errorState(err, () => showBlocks(slot)));
  } finally {
    blocksPanel.setAttribute('aria-busy', 'false');
  }
}

async function openBlockForm(slot) {
  const start = new Date(Math.ceil(Date.now() / 900000) * 900000);
  const saved = await formModal({
    title: `Block slot ${slot.slotNumber}`,
    submitText: 'Block slot',
    intro: 'A blocked slot is not allocated to new bookings while the block is in effect. Times are facility time.',
    fields: [
      field('From', input('startTime', { type: 'datetime-local', required: true, value: toFacilityLocalInput(start) }), { col: 'col-sm-6' }),
      field('Until', input('endTime', { type: 'datetime-local', required: true, value: toFacilityLocalInput(new Date(start.getTime() + 2 * 3600000)) }), { col: 'col-sm-6' }),
      field('Reason', input('reason', { maxlength: 255, required: true, placeholder: 'Maintenance' })),
    ],
    validate: (v) => {
      const errors = {};
      if (!v.startTime) errors.startTime = 'Start time is required.';
      if (!v.endTime) errors.endTime = 'End time is required.';
      else if (v.startTime && v.endTime <= v.startTime) errors.endTime = 'End time must be after start time.';
      if (!v.reason) errors.reason = 'Reason is required.';
      return errors;
    },
    onSubmit: (v) => api.post(`/api/admin/slots/${slot.id}/blocks`, { startTime: v.startTime, endTime: v.endTime, reason: v.reason }),
  });
  if (saved) {
    toast(`Slot ${slot.slotNumber} blocked.`, { tone: 'success' });
    showBlocks(slot);
  }
}

async function cancelBlock(block, button) {
  const ok = await confirmDialog({
    title: 'Cancel this block?', danger: true, confirmText: 'Cancel block', cancelText: 'Keep block',
    body: `Slot ${block.slotNumber} becomes available for allocation again from now.`,
  });
  if (!ok) return;
  try {
    await withButtonLoading(button, () => api.post(`/api/admin/blocks/${block.id}/cancel`));
    toast('Block cancelled.', { tone: 'success' });
  } catch (err) {
    toastError(err, 'The block could not be cancelled.');
  }
  showBlocks(selected);
}

load();
