// Customer profile:
//   GET /api/users/me                -> UserResponse
//   PUT /api/users/me {name, phone}  -> UserResponse (email is not editable)
//   PUT /api/users/me/password {currentPassword, newPassword} -> 204
//       422 INVALID_CURRENT_PASSWORD; 400 field "newPasswordValid" for the length rule.
import { api, ApiError } from '../api.js';
import { bootPortal, updateShellUser } from '../shell.js';
import {
  toast, showFieldErrors, clearFieldErrors, withButtonLoading, wirePasswordToggles,
} from '../ui.js';
import { date } from '../format.js';
import {
  validate, required, maxLength, phone, password, matches, formValues, FIELD_ALIASES,
} from '../validation.js';

const profileForm = document.getElementById('profile-form');
const passwordForm = document.getElementById('password-form');
let saved = null;

function fill(user) {
  saved = user;
  profileForm.elements.name.value = user.name;
  profileForm.elements.phone.value = user.phone || '';
  document.getElementById('email').value = user.email;
  document.querySelector('[data-member-since]').textContent = date(user.createdAt);
}

await bootPortal();
fill(await api.get('/api/users/me'));
wirePasswordToggles(passwordForm);

profileForm.addEventListener('reset', (e) => {
  e.preventDefault();
  clearFieldErrors(profileForm);
  fill(saved);
});

profileForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  clearFieldErrors(profileForm);
  const values = formValues(profileForm);
  const check = validate(values, {
    name: [required('Full name'), maxLength(100, 'Full name')],
    phone: [required('Phone'), phone()],
  });
  if (!check.valid) { showFieldErrors(profileForm, check); return; }
  try {
    const updated = await withButtonLoading(profileForm.querySelector('[type=submit]'),
      () => api.put('/api/users/me', { name: values.name, phone: values.phone }), 'Saving…');
    fill(updated);
    updateShellUser(updated);
    toast('Your details were saved.', { tone: 'success' });
  } catch (err) {
    showFieldErrors(profileForm, err instanceof ApiError ? err : new ApiError(0));
  }
});

passwordForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  clearFieldErrors(passwordForm);
  const values = formValues(passwordForm);
  const check = validate(values, {
    currentPassword: [required('Current password')],
    newPassword: [required('New password'), password()],
    confirmNewPassword: [required('Please confirm the new password'), matches('newPassword', 'Passwords do not match.')],
  });
  if (!check.valid) { showFieldErrors(passwordForm, check); return; }
  try {
    await withButtonLoading(passwordForm.querySelector('[type=submit]'), () => api.put('/api/users/me/password', {
      currentPassword: values.currentPassword, newPassword: values.newPassword,
    }), 'Updating…');
    passwordForm.reset();
    toast('Your password was changed. Use it next time you sign in.', { tone: 'success' });
  } catch (err) {
    if (err instanceof ApiError && err.errorCode === 'INVALID_CURRENT_PASSWORD') {
      showFieldErrors(passwordForm, { fieldErrors: { currentPassword: err.message } });
    } else {
      showFieldErrors(passwordForm, err instanceof ApiError ? err : new ApiError(0), { aliases: FIELD_ALIASES });
    }
  }
});
