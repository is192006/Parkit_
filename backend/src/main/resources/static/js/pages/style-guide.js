// Style guide: renders the shell in preview mode (no API calls except the public
// facility info) and exercises every shared component with sample data.
import { mountShell } from '../shell.js';
import {
  el, statusBadge, toast, confirmDialog, withButtonLoading, renderRows, renderPagination,
  skeletonRows, loadingState, emptyState, errorState, showFieldErrors, clearFieldErrors,
} from '../ui.js';
import { money, dateTimeRange, KNOWN_STATUSES } from '../format.js';
import { ApiError } from '../api.js';

const DEMO_USERS = {
  customer: { name: 'Asha Rao', email: 'asha@example.com', role: 'CUSTOMER' },
  admin: { name: 'Vikram Mehta', email: 'admin@parkit.example', role: 'ADMIN' },
};

function showShell(portal) {
  mountShell({ portal, active: 'dashboard', title: 'Style guide', user: DEMO_USERS[portal], demo: true });
}

// ------------------------------------------------------------------ swatches
const SWATCHES = [
  ['Background', '#F8FAFC', '--pk-bg'], ['Surface', '#FFFFFF', '--pk-surface'],
  ['Primary · navy', '#172554', '--pk-primary'], ['Accent · emerald', '#10B981', '--pk-accent'],
  ['Accent text', '#047857', '--pk-accent-text'], ['Text', '#0F172A', '--pk-text'],
  ['Muted text', '#64748B', '--pk-text-muted'], ['Border', '#E2E8F0', '--pk-border'],
  ['Danger', '#B91C1C', '--pk-danger'], ['Warning soft', '#FEF3C7', '--pk-warning-soft'],
  ['Info soft', '#DBEAFE', '--pk-info-soft'], ['Success soft', '#D1FAE5', '--pk-accent-soft'],
];

function renderSwatches() {
  document.getElementById('sg-swatches').append(...SWATCHES.map(([name, hex, token]) => el('div', { class: 'col-6 col-md-4 col-xl-2' },
    el('div', { class: 'swatch' },
      el('div', { class: 'swatch-chip', style: { background: hex } }),
      el('div', { class: 'swatch-body' }, el('div', { class: 'fw-medium' }, name), el('code', {}, `${hex} · ${token}`))))));
}

// ------------------------------------------------------------------ table
const SAMPLE = [
  ['PK-7F3K2Q', 'Asha Rao', '2026-11-19T04:00:00Z', '2026-11-19T06:00:00Z', 'C-12', '80.00', 'CONFIRMED'],
  ['PK-2M9D4L', 'Rahul Verma', '2026-11-19T03:30:00Z', '2026-11-19T05:30:00Z', 'C-03', '80.00', 'CHECKED_IN'],
  ['PK-8Q1W7E', 'Neha Gupta', '2026-11-19T05:00:00Z', '2026-11-19T06:00:00Z', 'B-07', '20.00', 'PENDING_PAYMENT'],
  ['PK-5T6Y2U', 'Imran Khan', '2026-11-18T10:00:00Z', '2026-11-18T14:00:00Z', 'C-08', '160.00', 'COMPLETED'],
  ['PK-3R4E5W', 'Priya Nair', '2026-11-18T08:00:00Z', '2026-11-18T09:00:00Z', 'B-02', '20.00', 'CANCELLED'],
].map(([reference, customer, start, end, slot, amount, status]) => ({ reference, customer, start, end, slot, amount, status }));

const COLUMNS = [
  { label: 'Reference', render: (r) => el('code', {}, r.reference) },
  { label: 'Customer', key: 'customer' },
  { label: 'When', render: (r) => dateTimeRange(r.start, r.end) },
  { label: 'Slot', key: 'slot' },
  { label: 'Amount', render: (r) => money(r.amount), class: 'text-end tabular' },
  { label: 'Status', render: (r) => statusBadge(r.status) },
];

let page = 0;
function renderTable() {
  const body = document.getElementById('sg-table-body');
  renderRows(body, COLUMNS, SAMPLE);
  renderPagination(document.getElementById('sg-pagination'), { page, totalPages: 4, totalElements: 18 }, (p) => {
    page = p; renderTable();
  });
}

async function reloadTable(button) {
  const body = document.getElementById('sg-table-body');
  await withButtonLoading(button, async () => {
    body.replaceChildren(...skeletonRows(COLUMNS.length));
    await new Promise((r) => setTimeout(r, 1200));
    renderTable();
  }, 'Loading…');
}

// ------------------------------------------------------------------ wiring
function wire() {
  document.querySelectorAll('input[name="sg-portal"]').forEach((r) => r.addEventListener('change', () => showShell(r.value)));

  document.getElementById('sg-badges').append(...KNOWN_STATUSES.map((s) => statusBadge(s)));
  renderSwatches();
  renderTable();
  document.getElementById('sg-table-reload').addEventListener('click', (e) => reloadTable(e.currentTarget));

  document.getElementById('sg-loading-btn').addEventListener('click', (e) => withButtonLoading(
    e.currentTarget, () => new Promise((r) => setTimeout(r, 1500)), 'Saving…'));

  const form = document.getElementById('sg-form');
  form.addEventListener('submit', (e) => {
    e.preventDefault();
    showFieldErrors(form, new ApiError(400, {
      detail: 'One or more fields are invalid.', errorCode: 'VALIDATION_FAILED',
      fieldErrors: { name: 'Name is required.', email: 'Enter a valid email address.' },
    }));
  });
  form.addEventListener('reset', () => clearFieldErrors(form));

  const messages = {
    success: ['Booking confirmed', 'Your QR code is ready.'],
    info: [null, 'Your slot is held for 5 minutes.'],
    warning: [null, 'Your payment hold expires in 1 minute.'],
    danger: [null, 'Payment failed. You can try again.'],
  };
  document.querySelectorAll('[data-sg-toast]').forEach((b) => b.addEventListener('click', () => {
    const tone = b.dataset.sgToast;
    toast(messages[tone][1], { tone, title: messages[tone][0] || undefined });
  }));

  document.getElementById('sg-confirm').addEventListener('click', async () => {
    const ok = await confirmDialog({
      title: 'Cancel this booking?',
      body: 'Booking PK-7F3K2Q will be cancelled and ₹80.00 refunded to the original payment method.',
      confirmText: 'Cancel booking', cancelText: 'Keep booking', danger: true,
    });
    toast(ok ? 'Booking cancelled (preview).' : 'Kept the booking.', { tone: ok ? 'success' : 'info' });
  });

  document.getElementById('sg-loading').append(loadingState('Loading bookings…'));
  document.getElementById('sg-empty').append(emptyState({
    icon: 'calendar-x', title: 'No bookings yet', text: 'When you book a slot it will appear here.',
    action: el('button', { type: 'button', class: 'btn btn-accent btn-sm' }, 'Book parking'),
  }));
  document.getElementById('sg-error').append(errorState(new ApiError(0), () => toast('Retrying… (preview)')));
}

showShell('customer');
wire();
