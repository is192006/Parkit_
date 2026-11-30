/**
 * Session state and role routing. The backend is the authority: these checks only
 * decide what to show; every API call is still authorised server-side.
 */
import { api, ApiError } from './api.js';

export const ROLES = Object.freeze({ CUSTOMER: 'CUSTOMER', ADMIN: 'ADMIN' });
export const LOGIN_PATH = '/login.html';
export const HOME = Object.freeze({ CUSTOMER: '/customer/index.html', ADMIN: '/admin/index.html' });

let current = null;      // cached user for this page view
let inflight = null;

/** The signed-in user ({id, name, email, phone, role, ...}) or null when signed out. */
export async function currentUser({ refresh = false } = {}) {
  if (current && !refresh) return current;
  inflight ??= api.get('/api/auth/me', { notifyUnauthorized: false })
    .then((u) => { current = u; return u; })
    .catch((err) => {
      if (err instanceof ApiError && err.isUnauthorized) { current = null; return null; }
      throw err;
    })
    .finally(() => { inflight = null; });
  return inflight;
}

export function homeFor(role) {
  return HOME[role] || LOGIN_PATH;
}

/**
 * Accepts only same-origin relative paths ("/customer/..."), never "//host" or
 * absolute URLs, so a crafted ?next= cannot redirect off-site.
 */
export function safeNext(next, fallback = '/') {
  if (typeof next !== 'string') return fallback;
  if (!next.startsWith('/') || next.startsWith('//') || next.startsWith('/\\')) return fallback;
  try {
    const url = new URL(next, window.location.origin);
    if (url.origin !== window.location.origin) return fallback;
    return url.pathname + url.search + url.hash;
  } catch {
    return fallback;
  }
}

/**
 * Where to go after signing in: the requested ?next= page when it belongs to the
 * user's own portal, otherwise the role's home. An admin is never sent into the
 * customer portal (or the reverse) by a crafted link.
 */
export function destinationFor(user, next) {
  const home = homeFor(user.role);
  const target = safeNext(next, '');
  const prefix = user.role === ROLES.ADMIN ? '/admin/' : '/customer/';
  return target.startsWith(prefix) ? target : home;
}

export function loginUrl(next = window.location.pathname + window.location.search) {
  return `${LOGIN_PATH}?next=${encodeURIComponent(safeNext(next, '/'))}`;
}

export function redirectToLogin() {
  window.location.replace(loginUrl());
}

/**
 * Guards a portal page. Signed out -> login (with ?next=); wrong role -> that
 * role's own home. Resolves with the user when access is allowed.
 * Never resolves when it redirects, so callers can simply `await` it.
 */
export async function requireRole(role) {
  const user = await currentUser();
  if (!user) {
    redirectToLogin();
    return new Promise(() => {});
  }
  if (user.role !== role) {
    window.location.replace(homeFor(user.role));
    return new Promise(() => {});
  }
  return user;
}

export async function logout() {
  try {
    await api.post('/api/auth/logout', undefined, { notifyUnauthorized: false });
  } catch (err) {
    // Already signed out is fine; anything else still ends the local view.
    if (!(err instanceof ApiError)) throw err;
  }
  current = null;
  window.location.replace(`${LOGIN_PATH}?signedOut=1`);
}

/** Any later 401 (session expired mid-use) sends the user to sign in again. */
let unauthorizedHandled = false;
window.addEventListener('parkit:unauthorized', () => {
  if (unauthorizedHandled) return;
  unauthorizedHandled = true;
  current = null;
  redirectToLogin();
});
