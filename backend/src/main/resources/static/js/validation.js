/**
 * Client-side checks that mirror the server's bean validation (dto/request/*,
 * ValidationPatterns). They give instant feedback only; the server's answer is
 * always authoritative and shown when it differs.
 */

/** ValidationPatterns.PHONE */
export const PHONE_PATTERN = /^\+?[0-9][0-9 -]{5,18}[0-9]$/;
export const PHONE_MESSAGE = 'Enter a valid phone number (7–20 digits; +, spaces and hyphens allowed).';
/** ValidationPatterns.PASSWORD_MIN_LENGTH / PASSWORD_MAX_BYTES */
export const PASSWORD_MIN = 8;
export const PASSWORD_MAX_BYTES = 72;
export const PASSWORD_MESSAGE = 'Use at least 8 characters (at most 72 bytes).';
const EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export function isValidPassword(value) {
  return typeof value === 'string' && value.length >= PASSWORD_MIN && value.trim() !== ''
    && new TextEncoder().encode(value).length <= PASSWORD_MAX_BYTES;
}

/** Server-side field names for class-level rules, mapped to input names. */
export const FIELD_ALIASES = Object.freeze({
  passwordValid: 'password',
  newPasswordValid: 'newPassword',
  electricConsistent: 'electric',
});

/**
 * Tiny rule runner. rules: { field: [[predicate(value, values), message], ...] }.
 * Returns { fieldErrors } (empty object when valid), the shape showFieldErrors accepts.
 */
export function validate(values, rules) {
  const fieldErrors = {};
  for (const [field, checks] of Object.entries(rules)) {
    for (const [ok, message] of checks) {
      if (!ok(values[field], values)) { fieldErrors[field] = message; break; }
    }
  }
  return { fieldErrors, isValidation: true, get valid() { return Object.keys(fieldErrors).length === 0; } };
}

export const required = (label) => [(v) => typeof v === 'string' ? v.trim() !== '' : v != null, `${label} is required.`];
export const maxLength = (n, label) => [(v) => !v || v.trim().length <= n, `${label} must be at most ${n} characters.`];
export const email = () => [(v) => !v || EMAIL_PATTERN.test(v.trim()), 'Enter a valid email address.'];
export const phone = () => [(v) => !v || PHONE_PATTERN.test(v.trim()), PHONE_MESSAGE];
export const password = () => [isValidPassword, PASSWORD_MESSAGE];
export const matches = (other, message) => [(v, all) => v === all[other], message];

/** Reads a form into a plain object of trimmed strings / checkbox booleans. */
export function formValues(form) {
  const out = {};
  for (const elx of form.elements) {
    if (!elx.name || elx.disabled && elx.type !== 'checkbox') continue;
    if (elx.type === 'checkbox') out[elx.name] = elx.checked;
    else if (elx.type === 'password') out[elx.name] = elx.value; // never trim passwords
    else out[elx.name] = elx.value.trim();
  }
  return out;
}
