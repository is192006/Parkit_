// Registration: POST /api/auth/register {name, email, password, phone} -> 201 UserResponse.
// The request has no role field: the server always creates a CUSTOMER. On success the
// customer is signed in with the same credentials and taken to their dashboard.
import { api, ApiError } from '../api.js';
import { currentUser, destinationFor, LOGIN_PATH } from '../auth.js';
import { showFieldErrors, clearFieldErrors, setButtonLoading, wirePasswordToggles, themeToggle } from '../ui.js';
import {
  validate, required, maxLength, email, phone, password, matches, formValues, FIELD_ALIASES,
} from '../validation.js';

document.body.append(themeToggle({ floating: true }));
const next = new URLSearchParams(window.location.search).get('next');
const form = document.getElementById('register-form');
if (next) {
  document.querySelectorAll('[data-keep-next]').forEach((a) => {
    a.href = `${a.getAttribute('href')}?next=${encodeURIComponent(next)}`;
  });
}
wirePasswordToggles(form);

currentUser().then((user) => {
  if (user) window.location.replace(destinationFor(user, next));
}).catch(() => {});

const RULES = {
  name: [required('Full name'), maxLength(100, 'Full name')],
  email: [required('Email'), email(), maxLength(150, 'Email')],
  phone: [required('Phone'), phone()],
  password: [required('Password'), password()],
  confirmPassword: [required('Please confirm your password'), matches('password', 'Passwords do not match.')],
};

form.addEventListener('submit', async (event) => {
  event.preventDefault();
  clearFieldErrors(form);
  const values = formValues(form);
  const check = validate(values, RULES);
  if (!check.valid) { showFieldErrors(form, check); return; }

  const button = form.querySelector('button[type=submit]');
  setButtonLoading(button, true, 'Creating account…');
  try {
    await api.post('/api/auth/register', {
      name: values.name, email: values.email, password: values.password, phone: values.phone,
    }, { notifyUnauthorized: false });
  } catch (err) {
    setButtonLoading(button, false);
    if (err instanceof ApiError && err.status === 409) {
      showFieldErrors(form, { fieldErrors: { email: err.message } });
    } else {
      showFieldErrors(form, err instanceof ApiError ? err : new ApiError(0), { aliases: FIELD_ALIASES });
    }
    return;
  }
  try {
    const user = await api.post('/api/auth/login', { email: values.email, password: values.password },
      { notifyUnauthorized: false });
    window.location.assign(destinationFor(user, next));
  } catch {
    // Account exists; let the customer sign in manually.
    window.location.assign(`${LOGIN_PATH}?registered=1`);
  }
});
