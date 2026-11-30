// Customer vehicles:
//   GET  /api/vehicles                    -> VehicleResponse[] (active and deactivated)
//   POST /api/vehicles {registrationNumber, vehicleType, electric, description} -> 201
//        409 DUPLICATE_RESOURCE (registration taken), 422 invalid registration format
//   PUT  /api/vehicles/{id} {vehicleType, electric, description} -> registration is immutable
//        422 when the category changes while the vehicle has active/upcoming bookings
//   POST /api/vehicles/{id}/deactivate    -> 422 while it has active/upcoming bookings
// Only a CAR can be electric (400 field "electricConsistent").
import { api, ApiError } from '../api.js';
import { bootPortal } from '../shell.js';
import {
  el, icon, statusBadge, toast, toastError, confirmDialog, renderRows, skeletonRows, emptyState, errorState,
  showFieldErrors, clearFieldErrors, withButtonLoading,
} from '../ui.js';
import { date } from '../format.js';
import { validate, required, maxLength, formValues, FIELD_ALIASES } from '../validation.js';

const TYPE_LABEL = { CAR: 'Car', BIKE: 'Bike' };
const rows = document.getElementById('vehicle-rows');
const showInactive = document.getElementById('show-inactive');
const modalEl = document.getElementById('vehicle-modal');
const form = document.getElementById('vehicle-form');
const title = document.getElementById('vehicle-modal-title');
let vehicles = [];
let editing = null; // VehicleResponse being edited, or null when adding

await bootPortal();
const modal = new window.bootstrap.Modal(modalEl);

const COLUMNS = [
  { label: 'Registration', render: (v) => el('span', { class: 'vehicle-plate' }, v.registrationNumber) },
  {
    label: 'Type',
    render: (v) => el('span', { class: 'd-inline-flex align-items-center gap-2' },
      icon(v.vehicleType === 'BIKE' ? 'bicycle' : 'car-front'), TYPE_LABEL[v.vehicleType] || v.vehicleType,
      v.electric ? el('span', { class: 'status-badge tone-success' }, 'EV') : null),
  },
  { label: 'Description', render: (v) => v.description || el('span', { class: 'text-muted' }, '—') },
  { label: 'Added', render: (v) => date(v.createdAt) },
  { label: 'Status', render: (v) => statusBadge(v.active ? 'ACTIVE' : 'INACTIVE', v.active ? 'Active' : 'Deactivated') },
  {
    label: 'Actions',
    class: 'text-end',
    render: (v) => (v.active ? el('div', { class: 'd-inline-flex gap-1' },
      el('button', {
        type: 'button', class: 'btn btn-ghost btn-sm', dataset: { edit: v.id },
        'aria-label': `Edit ${v.registrationNumber}`, onclick: () => openEditor(v),
      }, icon('pencil'), el('span', { class: 'd-none d-xl-inline' }, 'Edit')),
      el('button', {
        type: 'button', class: 'btn btn-ghost btn-sm text-danger', dataset: { deactivate: v.id },
        'aria-label': `Deactivate ${v.registrationNumber}`, onclick: (e) => deactivate(v, e.currentTarget),
      }, icon('slash-circle'), el('span', { class: 'd-none d-xl-inline' }, 'Deactivate')))
      : el('span', { class: 'text-muted small' }, 'Read-only')),
  },
];

function render() {
  const list = showInactive.checked ? vehicles : vehicles.filter((v) => v.active);
  const hiddenCount = vehicles.length - list.length;
  renderRows(rows, COLUMNS, list, {
    empty: emptyState({
      icon: 'car-front',
      title: vehicles.length === 0 ? 'No vehicles yet' : 'No active vehicles',
      text: vehicles.length === 0
        ? 'Add the car or bike you want to park. You need at least one vehicle to book.'
        : `You have ${hiddenCount} deactivated vehicle${hiddenCount === 1 ? '' : 's'}. Add a new one to book parking.`,
      action: el('button', { type: 'button', class: 'btn btn-accent btn-sm', onclick: () => openEditor(null) }, icon('plus-lg'), 'Add vehicle'),
    }),
  });
}

async function load() {
  rows.replaceChildren(...skeletonRows(COLUMNS.length, 3));
  try {
    vehicles = await api.get('/api/vehicles');
    vehicles.sort((a, b) => Number(b.active) - Number(a.active) || a.registrationNumber.localeCompare(b.registrationNumber));
    render();
  } catch (err) {
    rows.replaceChildren(el('tr', {}, el('td', { colspan: COLUMNS.length, class: 'table-empty-cell p-0' }, errorState(err, load))));
  }
}

function syncElectric() {
  const isCar = form.elements.vehicleType.value === 'CAR';
  form.elements.electric.disabled = !isCar;
  if (!isCar) form.elements.electric.checked = false;
}

function openEditor(vehicle) {
  editing = vehicle;
  form.reset();
  clearFieldErrors(form);
  const reg = form.elements.registrationNumber;
  title.textContent = vehicle ? `Edit ${vehicle.registrationNumber}` : 'Add vehicle';
  reg.value = vehicle ? vehicle.registrationNumber : '';
  reg.readOnly = Boolean(vehicle);
  form.elements.vehicleType.value = vehicle ? vehicle.vehicleType : 'CAR';
  form.elements.electric.checked = vehicle ? vehicle.electric : false;
  form.elements.description.value = vehicle?.description || '';
  syncElectric();
  modal.show();
}

modalEl.addEventListener('shown.bs.modal', () => {
  (editing ? form.elements.vehicleType : form.elements.registrationNumber).focus();
});
form.elements.vehicleType.addEventListener('change', syncElectric);

form.addEventListener('submit', async (e) => {
  e.preventDefault();
  clearFieldErrors(form);
  const values = formValues(form);
  values.electric = form.elements.electric.checked;
  const check = validate(values, {
    registrationNumber: editing ? [] : [required('Registration number'), maxLength(30, 'Registration number'),
      [(v) => /^[A-Za-z0-9\s-]+$/.test(v), 'Use letters, digits, spaces or hyphens only.']],
    vehicleType: [required('Type')],
    description: [maxLength(150, 'Description')],
  });
  if (!check.valid) { showFieldErrors(form, check); return; }

  const body = { vehicleType: values.vehicleType, electric: values.electric, description: values.description || null };
  const button = form.querySelector('[type=submit]');
  try {
    const saved = await withButtonLoading(button, () => (editing
      ? api.put(`/api/vehicles/${editing.id}`, body)
      : api.post('/api/vehicles', { registrationNumber: values.registrationNumber, ...body })), 'Saving…');
    modal.hide();
    toast(editing ? `${saved.registrationNumber} was updated.` : `${saved.registrationNumber} was added.`, { tone: 'success' });
    await load();
  } catch (err) {
    if (err instanceof ApiError && err.status === 409) {
      showFieldErrors(form, { fieldErrors: { registrationNumber: err.message } });
    } else if (err instanceof ApiError && err.status === 422 && !editing) {
      showFieldErrors(form, { fieldErrors: { registrationNumber: err.message } });
    } else {
      showFieldErrors(form, err instanceof ApiError ? err : new ApiError(0), { aliases: FIELD_ALIASES });
    }
  }
});

async function deactivate(vehicle, button) {
  const ok = await confirmDialog({
    title: `Deactivate ${vehicle.registrationNumber}?`,
    body: 'You will no longer be able to book parking for this vehicle. Past bookings are kept. A vehicle with an active or upcoming booking cannot be deactivated.',
    confirmText: 'Deactivate', cancelText: 'Keep vehicle', danger: true,
  });
  if (!ok) return;
  try {
    await withButtonLoading(button, () => api.post(`/api/vehicles/${vehicle.id}/deactivate`), '');
    toast(`${vehicle.registrationNumber} was deactivated.`, { tone: 'success' });
    await load();
  } catch (err) {
    toastError(err);
  }
}

document.querySelector('[data-add-vehicle]').addEventListener('click', () => openEditor(null));
showInactive.addEventListener('change', render);

await load();
if (new URLSearchParams(window.location.search).get('add') === '1') openEditor(null);
