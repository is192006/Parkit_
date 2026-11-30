/**
 * Reusable UI components. Everything is built with DOM APIs and textContent, so
 * data from the API is never interpreted as HTML (no innerHTML with user data).
 * Bootstrap's bundle (window.bootstrap) provides modal, toast, dropdown, offcanvas.
 */
import { statusInfo } from './format.js';
import { ApiError } from './api.js';

/* ----------------------------------------------------------------- DOM helper */

/**
 * el('button', { class: 'btn btn-primary', type: 'button', onclick: fn, 'aria-label': 'x' }, 'Save')
 * Children may be strings (inserted as text), Nodes, arrays, or null/false (skipped).
 */
export function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === undefined || v === null || v === false) continue;
    if (k === 'class') node.className = v;
    else if (k === 'dataset') Object.assign(node.dataset, v);
    else if (k === 'style' && typeof v === 'object') Object.assign(node.style, v);
    else if (k.startsWith('on') && typeof v === 'function') node.addEventListener(k.slice(2), v);
    else if (v === true) node.setAttribute(k, '');
    else node.setAttribute(k, String(v));
  }
  append(node, children);
  return node;
}

function append(node, children) {
  for (const c of children.flat(Infinity)) {
    if (c === null || c === undefined || c === false) continue;
    node.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
}

/** Bootstrap Icons glyph, hidden from assistive technology. */
export function icon(name, extraClass = '') {
  return el('i', { class: `bi bi-${name}${extraClass ? ` ${extraClass}` : ''}`, 'aria-hidden': 'true' });
}

export function clear(node) {
  node.replaceChildren();
  return node;
}

export function $(selector, root = document) {
  return root.querySelector(selector);
}

/* ----------------------------------------------------------------- badges */

/** Status pill with label and colour for any API status value. */
export function statusBadge(status, labelOverride) {
  const { label, tone } = statusInfo(status);
  return el('span', { class: `status-badge tone-${tone}`, dataset: { status: status || '' } }, labelOverride || label);
}

/* ----------------------------------------------------------------- toasts */

const TOAST_ICONS = { success: 'check-circle-fill', danger: 'exclamation-octagon-fill', warning: 'exclamation-triangle-fill', info: 'info-circle-fill' };

function toastContainer() {
  let c = document.getElementById('toast-container');
  if (!c) {
    c = el('div', { id: 'toast-container', class: 'toast-container position-fixed top-0 end-0 p-3' });
    document.body.append(c);
  }
  return c;
}

/**
 * Non-blocking notification. Errors use role="alert" (announced immediately),
 * others role="status" (polite).
 * @param {string} message
 * @param {{tone?: 'success'|'danger'|'warning'|'info', title?: string, delay?: number}} [opts]
 */
export function toast(message, { tone = 'info', title, delay = 5000 } = {}) {
  const urgent = tone === 'danger';
  const node = el('div', {
    class: `toast tone-${tone}`,
    role: urgent ? 'alert' : 'status',
    'aria-live': urgent ? 'assertive' : 'polite',
    'aria-atomic': 'true',
  },
  el('div', { class: 'd-flex align-items-start gap-2 p-3' },
    el('span', { class: 'toast-icon' }, icon(TOAST_ICONS[tone] || TOAST_ICONS.info)),
    el('div', { class: 'flex-grow-1' },
      title ? el('div', { class: 'fw-semibold mb-1' }, title) : null,
      el('div', {}, message)),
    el('button', { type: 'button', class: 'btn-close btn-sm', 'data-bs-dismiss': 'toast', 'aria-label': 'Close' })));
  toastContainer().append(node);
  const t = window.bootstrap.Toast.getOrCreateInstance(node, { delay, autohide: delay > 0 });
  node.addEventListener('hidden.bs.toast', () => node.remove());
  t.show();
  return node;
}

/** Toast for any error, using the server's message when it is an ApiError. */
export function toastError(err, fallback = 'Something went wrong.') {
  const message = err instanceof ApiError ? err.message : fallback;
  if (!(err instanceof ApiError)) console.error(err);
  return toast(message, { tone: 'danger' });
}

/* ----------------------------------------------------------------- modals */

/**
 * Accessible confirmation dialog. Resolves true (confirmed) or false (cancelled / closed).
 * Focus moves into the dialog and returns to the previously focused element.
 */
export function confirmDialog({
  title = 'Are you sure?', body = '', confirmText = 'Confirm', cancelText = 'Cancel', danger = false,
} = {}) {
  return new Promise((resolve) => {
    const id = `dlg-${Math.random().toString(36).slice(2, 9)}`;
    const confirmBtn = el('button', { type: 'button', class: `btn ${danger ? 'btn-danger' : 'btn-primary'}` }, confirmText);
    const modal = el('div', { class: 'modal fade', tabindex: '-1', 'aria-labelledby': `${id}-title`, 'aria-modal': 'true', role: 'dialog' },
      el('div', { class: 'modal-dialog modal-dialog-centered' },
        el('div', { class: 'modal-content' },
          el('div', { class: 'modal-header' },
            el('h2', { class: 'modal-title', id: `${id}-title` }, title),
            el('button', { type: 'button', class: 'btn-close', 'data-bs-dismiss': 'modal', 'aria-label': 'Close' })),
          body ? el('div', { class: 'modal-body' }, body instanceof Node ? body : el('p', { class: 'mb-0' }, body)) : null,
          el('div', { class: 'modal-footer' },
            el('button', { type: 'button', class: 'btn btn-outline-primary', 'data-bs-dismiss': 'modal' }, cancelText),
            confirmBtn))));
    const opener = document.activeElement;
    let result = false;
    document.body.append(modal);
    const instance = new window.bootstrap.Modal(modal);
    confirmBtn.addEventListener('click', () => { result = true; instance.hide(); });
    modal.addEventListener('shown.bs.modal', () => confirmBtn.focus());
    modal.addEventListener('hidden.bs.modal', () => {
      instance.dispose();
      modal.remove();
      if (opener && typeof opener.focus === 'function') opener.focus();
      resolve(result);
    });
    instance.show();
  });
}

/* ----------------------------------------------------------------- loading */

/** Shows a spinner in a button and disables it; returns a restore function. */
export function setButtonLoading(button, loading = true, busyText) {
  if (loading) {
    if (button.dataset.originalContent === undefined) {
      button.dataset.originalContent = '1';
      button._pkOriginal = Array.from(button.childNodes);
    }
    button.disabled = true;
    button.setAttribute('aria-busy', 'true');
    button.replaceChildren(
      el('span', { class: 'spinner-border', role: 'status', 'aria-hidden': 'true' }),
      el('span', {}, busyText || button.textContent.trim() || 'Working…'));
  } else if (button._pkOriginal) {
    button.replaceChildren(...button._pkOriginal);
    delete button._pkOriginal;
    delete button.dataset.originalContent;
    button.disabled = false;
    button.removeAttribute('aria-busy');
  }
  return () => setButtonLoading(button, false);
}

/** Runs an async action with the button in its loading state. */
export async function withButtonLoading(button, action, busyText) {
  setButtonLoading(button, true, busyText);
  try {
    return await action();
  } finally {
    setButtonLoading(button, false);
  }
}

/** Centered spinner with a label (announced politely). */
export function loadingState(label = 'Loading…') {
  return el('div', { class: 'loading-overlay', role: 'status', 'aria-live': 'polite' },
    el('span', { class: 'spinner-border spinner-border-sm', 'aria-hidden': 'true' }),
    el('span', {}, label));
}

/** Placeholder rows for a table while data loads. */
export function skeletonRows(columns, rows = 4) {
  return Array.from({ length: rows }, () => el('tr', { 'aria-hidden': 'true' },
    Array.from({ length: columns }, (_, i) => el('td', {},
      el('span', { class: 'skeleton', style: { width: `${i === 0 ? 70 : 40 + ((i * 17) % 40)}%` } })))));
}

/* ----------------------------------------------------------------- empty / error */

/**
 * @param {{icon?: string, title: string, text?: string, action?: Node, headingLevel?: number}} opts
 */
export function emptyState({ icon: iconName = 'inbox', title, text, action, headingLevel = 3 }) {
  return el('div', { class: 'empty-state' },
    el('div', { class: 'empty-icon' }, icon(iconName)),
    el(`h${headingLevel}`, {}, title),
    text ? el('p', {}, text) : null,
    action || null);
}

export function errorState(err, onRetry, { headingLevel = 3 } = {}) {
  const message = err instanceof ApiError ? err.message : 'This could not be loaded.';
  return emptyState({
    icon: 'exclamation-triangle',
    headingLevel,
    title: 'Something went wrong',
    text: message,
    action: onRetry ? el('button', { type: 'button', class: 'btn btn-outline-primary btn-sm', onclick: onRetry },
      icon('arrow-clockwise'), 'Try again') : null,
  });
}

/** Inline alert (role="alert" for danger so it is announced). */
export function alertBox(message, tone = 'danger') {
  return el('div', { class: `alert alert-${tone} d-flex gap-2 align-items-start`, role: tone === 'danger' ? 'alert' : 'status' },
    icon(TOAST_ICONS[tone] || TOAST_ICONS.info), el('div', {}, message));
}

/* ----------------------------------------------------------------- tables */

/**
 * Renders rows into a <tbody>. Columns: [{ label, render: row => Node|string, class? }].
 * Each cell gets data-label so .table-stack shows labels on small screens.
 */
export function renderRows(tbody, columns, rows, { empty } = {}) {
  clear(tbody);
  if (!rows || rows.length === 0) {
    tbody.append(el('tr', {}, el('td', { colspan: columns.length, class: 'table-empty-cell p-0' },
      empty || emptyState({ title: 'Nothing here yet' }))));
    return;
  }
  for (const row of rows) {
    tbody.append(el('tr', {}, columns.map((col) => {
      const value = col.render ? col.render(row) : row[col.key];
      return el('td', { 'data-label': col.label, class: col.class || null }, value ?? '—');
    })));
  }
}

/**
 * Simple pager for the API's PageResponse (0-based pages).
 * @param {HTMLElement} container
 * @param {{page: number, totalPages: number, totalElements?: number}} pageInfo
 * @param {(page: number) => void} onChange
 */
export function renderPagination(container, { page, totalPages, totalElements }, onChange) {
  clear(container);
  if (!totalPages || totalPages <= 1) {
    // Single page: still state how many results there are.
    if (totalElements) {
      container.append(el('span', { class: 'text-muted small' }, `${totalElements} result${totalElements === 1 ? '' : 's'}`));
    }
    return;
  }
  const item = (label, target, { disabled = false, active = false, aria } = {}) => el('li', { class: `page-item${disabled ? ' disabled' : ''}${active ? ' active' : ''}` },
    el('button', {
      type: 'button', class: 'page-link', disabled, 'aria-label': aria, 'aria-current': active ? 'page' : null,
      onclick: () => onChange(target),
    }, label));
  const items = [item(icon('chevron-left'), page - 1, { disabled: page <= 0, aria: 'Previous page' })];
  const start = Math.max(0, Math.min(page - 2, totalPages - 5));
  for (let p = start; p < Math.min(totalPages, start + 5); p++) {
    items.push(item(String(p + 1), p, { active: p === page, aria: `Page ${p + 1}` }));
  }
  items.push(item(icon('chevron-right'), page + 1, { disabled: page >= totalPages - 1, aria: 'Next page' }));
  container.append(el('nav', { class: 'd-flex align-items-center justify-content-between gap-3 flex-wrap', 'aria-label': 'Pagination' },
    totalElements != null ? el('span', { class: 'text-muted small' }, `${totalElements} result${totalElements === 1 ? '' : 's'}`) : el('span'),
    el('ul', { class: 'pagination pagination-sm' }, items)));
}

/* ----------------------------------------------------------------- forms */

/** Clears validation state set by showFieldErrors. */
export function clearFieldErrors(form) {
  form.querySelectorAll('.is-invalid').forEach((f) => {
    f.classList.remove('is-invalid');
    f.removeAttribute('aria-invalid');
  });
  form.querySelectorAll('.invalid-feedback[data-generated]').forEach((n) => n.remove());
  form.querySelectorAll('[data-form-alert]').forEach((n) => n.remove());
}

/**
 * aliases: { serverFieldName: inputName }, e.g. { passwordValid: 'password' }.
 * Shows server (or client) field errors next to inputs with the matching name;
 * errors without a matching input, and the general message, go in a form-level alert.
 * Focuses the first invalid field.
 */
export function showFieldErrors(form, err, { aliases = {} } = {}) {
  clearFieldErrors(form);
  const fieldErrors = err instanceof ApiError ? err.fieldErrors : (err?.fieldErrors || {});
  const unmatched = [];
  let first = null;
  for (const [rawName, message] of Object.entries(fieldErrors)) {
    // Server names for class-level rules (e.g. "passwordValid") map onto the real input.
    const name = aliases[rawName] || rawName;
    const input = form.elements.namedItem(name);
    if (!input || !(input instanceof HTMLElement)) { unmatched.push(message); continue; }
    const id = `${input.id || name}-error`;
    input.classList.add('is-invalid');
    input.setAttribute('aria-invalid', 'true');
    input.setAttribute('aria-describedby', [input.getAttribute('aria-describedby'), id].filter(Boolean).join(' '));
    // Placed after wrappers (input group, password field) so icons stay aligned;
    // d-block because it is then no longer a sibling of the .is-invalid input.
    const feedback = el('div', { class: 'invalid-feedback d-block', id, dataset: { generated: '1' } }, message);
    (input.closest('.input-group, .password-field, .form-check') || input).after(feedback);
    first ??= input;
  }
  const general = (!err?.isValidation && err?.message) ? err.message : null;
  if (general || unmatched.length) {
    const box = alertBox([general, ...unmatched].filter(Boolean).join(' '));
    box.dataset.formAlert = '1';
    box.tabIndex = -1;
    form.prepend(box);
  }
  (first || form.querySelector('[data-form-alert]'))?.focus?.();
}

/* ----------------------------------------------------------------- password fields */

/**
 * Wires every `.password-toggle` button (inside `.password-field`) to show/hide its
 * input. The button keeps an accurate aria-label and aria-pressed state.
 */
export function wirePasswordToggles(root = document) {
  root.querySelectorAll('.password-field .password-toggle').forEach((btn) => {
    const input = btn.closest('.password-field').querySelector('input');
    const sync = () => {
      const shown = input.type === 'text';
      btn.setAttribute('aria-pressed', String(shown));
      btn.setAttribute('aria-label', shown ? 'Hide password' : 'Show password');
      btn.replaceChildren(icon(shown ? 'eye-slash' : 'eye'));
    };
    btn.addEventListener('click', () => {
      input.type = input.type === 'password' ? 'text' : 'password';
      sync();
      input.focus();
    });
    sync();
  });
}

/* ----------------------------------------------------------------- theme */

/**
 * Light/dark switch (state lives in /js/theme.js, loaded in every page's <head>).
 * `floating` pins it to the top-right corner for pages without a top bar.
 */
export function themeToggle({ floating = false } = {}) {
  const theme = window.ParkitTheme;
  const btn = el('button', {
    type: 'button',
    class: `btn btn-ghost btn-icon theme-toggle${floating ? ' theme-toggle-floating' : ''}`,
    dataset: { action: 'toggle-theme' },
  });
  if (!theme) { btn.hidden = true; return btn; }
  const sync = () => {
    const dark = theme.get() === 'dark';
    const label = dark ? 'Switch to light mode' : 'Switch to dark mode';
    btn.replaceChildren(icon(dark ? 'sun' : 'moon-stars'), el('span', { class: 'visually-hidden' }, label));
    btn.setAttribute('aria-label', label);
    btn.setAttribute('aria-pressed', String(dark));
    btn.title = label;
  };
  btn.addEventListener('click', () => theme.toggle());
  document.addEventListener('parkit:themechange', sync);
  sync();
  return btn;
}
