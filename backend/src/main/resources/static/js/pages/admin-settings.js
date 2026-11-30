// Admin rates & facility settings (F4). Existing ADMIN endpoints:
//   GET /api/admin/rates                         -> RateResponse[]
//   PUT /api/admin/rates/{vehicleType} {hourlyRate, dailyRate}
//   GET /api/admin/facility-settings             -> FacilitySettingsResponse
//   PUT /api/admin/facility-settings {facilityName, openingTime, closingTime, open24Hours}
// Bookings keep the rates in force when they were made (rate snapshot); new rates
// apply to new quotes and bookings only.
import { api } from '../api.js';
import { bootPortal } from '../shell.js';
import { el, icon, toast, errorState, showFieldErrors, clearFieldErrors, withButtonLoading } from '../ui.js';
import { dateTime } from '../format.js';
import { formValues } from '../validation.js';
import { TYPE_LABEL, field, input } from '../admin-common.js';

const root = document.querySelector('[data-page-root]');
await bootPortal();

const MONEY = /^\d{1,8}(\.\d{1,2})?$/;

function rateForm(rate) {
  const type = rate.vehicleType;
  const updated = el('div', { class: 'text-muted small', dataset: { updated: '' } }, `Last changed ${dateTime(rate.updatedAt)}`);
  const form = el('form', { class: 'card h-100', novalidate: true, dataset: { rateForm: type } },
    el('div', { class: 'card-header' },
      el('h2', { class: 'card-title d-flex align-items-center gap-2' }, icon(type === 'BIKE' ? 'bicycle' : 'car-front'), `${TYPE_LABEL[type]} rates`)),
    el('div', { class: 'card-body' },
      el('div', { class: 'row g-3' },
        field('Hourly rate (₹)', input('hourlyRate', { type: 'number', min: '0.01', step: '0.01', inputmode: 'decimal', required: true, value: Number(rate.hourlyRate).toFixed(2) }), { col: 'col-sm-6' }),
        field('Daily rate (₹)', input('dailyRate', { type: 'number', min: '0.01', step: '0.01', inputmode: 'decimal', required: true, value: Number(rate.dailyRate).toFixed(2) }), { col: 'col-sm-6' })),
      el('div', { class: 'd-flex flex-wrap justify-content-between align-items-center gap-2 mt-3' }, updated,
        el('button', { type: 'submit', class: 'btn btn-primary' }, `Save ${TYPE_LABEL[type].toLowerCase()} rates`))));
  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    clearFieldErrors(form);
    const v = formValues(form);
    const errors = {};
    for (const k of ['hourlyRate', 'dailyRate']) {
      if (!MONEY.test(v[k]) || Number(v[k]) <= 0) errors[k] = 'Enter an amount above 0 with at most 2 decimals.';
    }
    if (Object.keys(errors).length) { showFieldErrors(form, { fieldErrors: errors, isValidation: true }); return; }
    try {
      const saved = await withButtonLoading(form.querySelector('[type=submit]'),
        () => api.put(`/api/admin/rates/${type}`, { hourlyRate: Number(v.hourlyRate), dailyRate: Number(v.dailyRate) }), 'Saving…');
      updated.textContent = `Last changed ${dateTime(saved.updatedAt)}`;
      toast(`${TYPE_LABEL[type]} rates saved. They apply to new bookings.`, { tone: 'success' });
    } catch (err) {
      showFieldErrors(form, err);
    }
  });
  return form;
}

function facilityForm(f) {
  const updated = el('div', { class: 'text-muted small', dataset: { updated: '' } }, `Last changed ${dateTime(f.updatedAt)}`);
  const allDay = el('input', { class: 'form-check-input', type: 'checkbox', role: 'switch', id: 'open24Hours', name: 'open24Hours', checked: f.open24Hours ? true : null });
  const opening = input('openingTime', { type: 'time', required: true, value: (f.openingTime || '').slice(0, 5) });
  const closing = input('closingTime', { type: 'time', required: true, value: (f.closingTime || '').slice(0, 5) });
  const hours = el('div', { class: 'row g-3', dataset: { hours: '' } },
    field('Opens at', opening, { col: 'col-sm-6' }), field('Closes at', closing, { col: 'col-sm-6' }));
  const sync = () => { hours.hidden = allDay.checked; };
  allDay.addEventListener('change', sync);
  sync();
  const form = el('form', { class: 'card', novalidate: true, dataset: { facilityForm: '' } },
    el('div', { class: 'card-header' }, el('h2', { class: 'card-title' }, 'Facility')),
    el('div', { class: 'card-body' },
      el('div', { class: 'row g-3 mb-3' },
        field('Facility name', input('facilityName', { maxlength: 150, required: true, value: f.facilityName }), { col: 'col-md-8' }),
        field('Time zone', input('timezone', { value: f.timezone, readonly: true, disabled: true }), { col: 'col-md-4', help: 'Fixed; all times are shown in this zone.' })),
      el('div', { class: 'form-check form-switch mb-3' }, allDay, el('label', { class: 'form-check-label', for: 'open24Hours' }, 'Open 24 hours')),
      hours,
      el('div', { class: 'd-flex flex-wrap justify-content-between align-items-center gap-2 mt-3' }, updated,
        el('button', { type: 'submit', class: 'btn btn-primary' }, 'Save facility settings'))));
  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    clearFieldErrors(form);
    const v = formValues(form);
    const errors = {};
    if (!v.facilityName) errors.facilityName = 'Facility name is required.';
    if (!v.open24Hours) {
      if (!v.openingTime) errors.openingTime = 'Opening time is required.';
      if (!v.closingTime) errors.closingTime = 'Closing time is required.';
      if (v.openingTime && v.openingTime === v.closingTime) errors.closingTime = 'Closing time must differ from opening time unless open 24 hours.';
    }
    if (Object.keys(errors).length) { showFieldErrors(form, { fieldErrors: errors, isValidation: true }); return; }
    const body = {
      facilityName: v.facilityName,
      open24Hours: v.open24Hours,
      // Open 24 hours is stored as 00:00-00:00, like the seed data.
      openingTime: v.open24Hours ? '00:00' : v.openingTime,
      closingTime: v.open24Hours ? '00:00' : v.closingTime,
    };
    try {
      const saved = await withButtonLoading(form.querySelector('[type=submit]'), () => api.put('/api/admin/facility-settings', body), 'Saving…');
      updated.textContent = `Last changed ${dateTime(saved.updatedAt)}`;
      toast('Facility settings saved.', { tone: 'success' });
    } catch (err) {
      showFieldErrors(form, err, { aliases: { hoursConsistent: 'closingTime' } });
    }
  });
  return form;
}

async function load() {
  root.setAttribute('aria-busy', 'true');
  try {
    const [rates, facility] = await Promise.all([api.get('/api/admin/rates'), api.get('/api/admin/facility-settings')]);
    const order = { CAR: 0, BIKE: 1 };
    root.replaceChildren(
      el('div', { class: 'row g-3 mb-4' },
        [...rates].sort((a, b) => order[a.vehicleType] - order[b.vehicleType]).map((r) => el('div', { class: 'col-lg-6' }, rateForm(r)))),
      el('p', { class: 'text-muted small mb-4' }, icon('info-circle'), ' Existing bookings keep the rates they were made with.'),
      facilityForm(facility));
  } catch (err) {
    root.replaceChildren(el('div', { class: 'card' }, errorState(err, load)));
  } finally {
    root.setAttribute('aria-busy', 'false');
  }
}

load();
