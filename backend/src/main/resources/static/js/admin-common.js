/**
 * Shared pieces of the admin portal (F4): a form modal built on Bootstrap's modal,
 * small field builders and the simulated-outcome selector. Server validation
 * errors are shown next to the matching input (showFieldErrors) and the modal
 * stays open; it closes only after onSubmit succeeds.
 */
import { ApiError } from './api.js';
import { el, icon, showFieldErrors, clearFieldErrors, setButtonLoading } from './ui.js';
import { formValues } from './validation.js';

export const TYPE_LABEL = { CAR: 'Car', BIKE: 'Bike' };

export const adminUrls = {
  booking: (ref) => `/admin/booking.html?ref=${encodeURIComponent(ref)}`,
  bookings: (query = {}) => `/admin/bookings.html${Object.keys(query).length ? `?${new URLSearchParams(query)}` : ''}`,
  customer: (email) => `/admin/customers.html?q=${encodeURIComponent(email)}`,
};

let seq = 0;

/** Labelled form control in a grid column. `control` is an <input>/<select>/<textarea>. */
export function field(label, control, { col = 'col-12', help } = {}) {
  seq += 1;
  control.id ||= `f-${control.name || 'x'}-${seq}`;
  if (help) control.setAttribute('aria-describedby', `${control.id}-help`);
  return el('div', { class: col },
    el('label', { class: 'form-label', for: control.id }, label),
    control,
    help ? el('div', { class: 'form-text', id: `${control.id}-help` }, help) : null);
}

export function input(name, attrs = {}) {
  return el('input', { class: 'form-control', name, ...attrs });
}

export function select(name, options, value) {
  return el('select', { class: 'form-select', name },
    options.map(([v, label]) => el('option', { value: v, selected: v === value ? true : null }, label)));
}

/** Simulated gateway result for payments/refunds (no money moves). */
export function outcomeField(name, label = 'Simulated result') {
  return field(label, select(name, [['SUCCESS', 'Success'], ['FAILURE', 'Failure']], 'SUCCESS'),
    { help: 'Payments and refunds are simulated; choose the result to record.' });
}

/**
 * Opens a modal form. Resolves with onSubmit's result, or null when dismissed.
 * @param {{title: string, fields: Node[], submitText?: string, danger?: boolean, intro?: string,
 *          validate?: (values) => object|null, onSubmit: (values: object) => Promise<any>}} opts
 */
export function formModal({ title, fields, submitText = 'Save', danger = false, intro, validate, onSubmit }) {
  return new Promise((resolve) => {
    seq += 1;
    const id = `modal-${seq}`;
    const submit = el('button', { type: 'submit', class: `btn ${danger ? 'btn-danger' : 'btn-primary'}` }, submitText);
    const form = el('form', { class: 'modal-content', novalidate: true },
      el('div', { class: 'modal-header' },
        el('h2', { class: 'modal-title', id: `${id}-title` }, title),
        el('button', { type: 'button', class: 'btn-close', 'data-bs-dismiss': 'modal', 'aria-label': 'Close' })),
      el('div', { class: 'modal-body' },
        intro ? el('p', { class: 'text-muted small' }, intro) : null,
        el('div', { class: 'row g-3' }, fields)),
      el('div', { class: 'modal-footer' },
        el('button', { type: 'button', class: 'btn btn-outline-primary', 'data-bs-dismiss': 'modal' }, 'Cancel'),
        submit));
    const modal = el('div', {
      class: 'modal fade', id, tabindex: '-1', 'aria-labelledby': `${id}-title`, 'aria-modal': 'true', role: 'dialog',
    }, el('div', { class: 'modal-dialog modal-dialog-centered' }, form));
    const opener = document.activeElement;
    let result = null;
    document.body.append(modal);
    const instance = new window.bootstrap.Modal(modal);

    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      clearFieldErrors(form);
      const values = formValues(form);
      const invalid = validate?.(values);
      if (invalid && Object.keys(invalid).length) {
        showFieldErrors(form, { fieldErrors: invalid, isValidation: true });
        return;
      }
      setButtonLoading(submit, true, 'Saving…');
      try {
        result = await onSubmit(values);
        instance.hide();
      } catch (err) {
        showFieldErrors(form, err instanceof ApiError ? err : new ApiError(0));
      } finally {
        setButtonLoading(submit, false);
      }
    });
    modal.addEventListener('shown.bs.modal', () => form.querySelector('input, select, textarea')?.focus());
    modal.addEventListener('hidden.bs.modal', () => {
      instance.dispose();
      modal.remove();
      if (opener && typeof opener.focus === 'function' && document.contains(opener)) opener.focus();
      resolve(result);
    });
    instance.show();
  });
}

/** Small "label: value" definition list used on detail pages. */
export function detailList(pairs) {
  return el('dl', { class: 'dl-grid mb-0' },
    pairs.filter(Boolean).map(([term, value]) => [el('dt', {}, term), el('dd', { dataset: { detail: term } }, value ?? '—')]));
}

/** Back link for detail pages. */
export function backLink(href, label) {
  return el('a', { class: 'btn btn-ghost btn-sm mb-3', href }, icon('arrow-left'), label);
}
