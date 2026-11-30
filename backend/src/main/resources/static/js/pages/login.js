// Sign in: POST /api/auth/login {email, password} -> UserResponse (role decides the portal).
// 401 INVALID_CREDENTIALS is shown on the form; it must not trigger the global
// "session expired" redirect, hence notifyUnauthorized: false.
import { api, ApiError } from '../api.js';
import { currentUser, destinationFor } from '../auth.js';
import { alertBox, showFieldErrors, clearFieldErrors, withButtonLoading, wirePasswordToggles, themeToggle } from '../ui.js';

document.body.append(themeToggle({ floating: true }));
import { validate, required, email, formValues } from '../validation.js';

const params = new URLSearchParams(window.location.search);
const next = params.get('next');
const form = document.getElementById('login-form');
const notice = document.querySelector('[data-page-notice]');

// Keep ?next= when switching to registration.
if (next) {
  document.querySelectorAll('[data-keep-next]').forEach((a) => {
    a.href = `${a.getAttribute('href')}?next=${encodeURIComponent(next)}`;
  });
}

if (params.get('registered') === '1') {
  notice.append(alertBox('Your account was created. Please sign in.', 'success'));
} else if (params.get('signedOut') === '1') {
  notice.append(alertBox('You have been signed out.', 'success'));
} else if (next) {
  notice.append(alertBox('Please sign in to continue.', 'info'));
}
notice.querySelectorAll('.alert').forEach((a) => a.classList.add('mb-4'));

wirePasswordToggles(form);

// Already signed in: go straight to the right portal.
currentUser().then((user) => {
  if (user) window.location.replace(destinationFor(user, next));
}).catch(() => {});

form.addEventListener('submit', async (event) => {
  event.preventDefault();
  clearFieldErrors(form);
  const values = formValues(form);
  const check = validate(values, { email: [required('Email'), email()], password: [required('Password')] });
  if (!check.valid) { showFieldErrors(form, check); return; }

  const button = form.querySelector('button[type=submit]');
  try {
    const user = await withButtonLoading(button, () => api.post('/api/auth/login',
      { email: values.email, password: values.password }, { notifyUnauthorized: false }), 'Signing in…');
    window.location.assign(destinationFor(user, next));
  } catch (err) {
    if (err instanceof ApiError && err.isUnauthorized) {
      showFieldErrors(form, new ApiError(401, { detail: 'Invalid email or password.' }));
      form.elements.password.value = '';
    } else {
      showFieldErrors(form, err instanceof ApiError ? err : new ApiError(0));
    }
  }
});
