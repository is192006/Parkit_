/**
 * REST client for the ParkIt API (same origin).
 *
 * - Session cookie (JSESSIONID, HttpOnly) is sent automatically: credentials 'same-origin'.
 * - CSRF: the server issues a JavaScript-readable XSRF-TOKEN cookie on any response;
 *   every state-changing request echoes it in the X-XSRF-TOKEN header. The cookie is
 *   read fresh on each request because login rotates it.
 * - Errors are RFC 7807 ProblemDetail JSON; they become ApiError instances.
 * - A 401 on a protected call emits a 'parkit:unauthorized' event (auth.js redirects).
 */

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);
const CSRF_COOKIE = 'XSRF-TOKEN';
const CSRF_HEADER = 'X-XSRF-TOKEN';

export class ApiError extends Error {
  /**
   * @param {number} status HTTP status (0 = network failure)
   * @param {object} problem parsed ProblemDetail body (may be empty)
   */
  constructor(status, problem = {}) {
    super(problem.detail || problem.title || defaultMessage(status));
    this.name = 'ApiError';
    this.status = status;
    this.errorCode = problem.errorCode || null;
    this.title = problem.title || null;
    this.fieldErrors = problem.fieldErrors || {};
    this.problem = problem;
  }

  get isValidation() { return this.status === 400 && Object.keys(this.fieldErrors).length > 0; }
  get isUnauthorized() { return this.status === 401; }
  get isForbidden() { return this.status === 403; }
  get isNotFound() { return this.status === 404; }
  get isConflict() { return this.status === 409; }
  get isNetwork() { return this.status === 0; }
}

function defaultMessage(status) {
  switch (status) {
    case 0: return 'Cannot reach ParkIt. Check your connection and try again.';
    case 401: return 'Your session has ended. Please sign in again.';
    case 403: return 'You do not have permission to do that.';
    case 404: return 'Not found.';
    case 409: return 'That conflicts with the current state. Refresh and try again.';
    case 410: return 'This has expired.';
    case 422: return 'The request could not be processed.';
    default: return status >= 500 ? 'Something went wrong on our side. Please try again.' : 'The request failed.';
  }
}

export function readCookie(name) {
  const prefix = `${name}=`;
  for (const part of document.cookie.split(';')) {
    const c = part.trim();
    if (c.startsWith(prefix)) return decodeURIComponent(c.slice(prefix.length));
  }
  return null;
}

let tokenPromise = null;

/** Ensures an XSRF-TOKEN cookie exists (page loads normally set it already). */
async function csrfToken() {
  let token = readCookie(CSRF_COOKIE);
  if (token) return token;
  tokenPromise ??= fetch('/api/health', { credentials: 'same-origin', cache: 'no-store' })
    .catch(() => null)
    .finally(() => { tokenPromise = null; });
  await tokenPromise;
  token = readCookie(CSRF_COOKIE);
  return token;
}

/** Builds "/api/x?a=1&b=2", skipping null/undefined/empty values. */
export function buildUrl(path, query) {
  if (!query) return path;
  const params = new URLSearchParams();
  for (const [k, v] of Object.entries(query)) {
    if (v === undefined || v === null || v === '') continue;
    if (Array.isArray(v)) v.forEach((item) => params.append(k, item));
    else params.append(k, String(v));
  }
  const qs = params.toString();
  return qs ? `${path}${path.includes('?') ? '&' : '?'}${qs}` : path;
}

/** A fresh idempotency key for payment / refund attempts. */
export function idempotencyKey() {
  if (crypto.randomUUID) return crypto.randomUUID();
  const b = crypto.getRandomValues(new Uint8Array(16));
  return Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('');
}

/**
 * @param {string} method
 * @param {string} path  must start with /api/
 * @param {object} [opts]
 * @param {object} [opts.query]   query parameters
 * @param {*}      [opts.body]    JSON-serialised when not FormData/Blob
 * @param {object} [opts.headers] extra headers (e.g. Idempotency-Key)
 * @param {'json'|'blob'|'text'|'response'} [opts.as] response handling (default json)
 * @param {boolean} [opts.notifyUnauthorized] emit 'parkit:unauthorized' on 401 (default true)
 * @param {AbortSignal} [opts.signal]
 */
export async function request(method, path, opts = {}) {
  const m = method.toUpperCase();
  if (!path.startsWith('/api/')) throw new Error(`API path must start with /api/: ${path}`);

  const headers = new Headers(opts.headers || {});
  if (!headers.has('Accept')) headers.set('Accept', 'application/json, application/problem+json');
  let body = opts.body;
  if (body !== undefined && !(body instanceof FormData) && !(body instanceof Blob)) {
    headers.set('Content-Type', 'application/json');
    body = JSON.stringify(body);
  }
  if (!SAFE_METHODS.has(m)) {
    const token = await csrfToken();
    if (token) headers.set(CSRF_HEADER, token);
  }

  let response;
  try {
    response = await fetch(buildUrl(path, opts.query), {
      method: m, headers, body, credentials: 'same-origin', cache: 'no-store', signal: opts.signal,
    });
  } catch (err) {
    if (err?.name === 'AbortError') throw err;
    throw new ApiError(0);
  }

  if (!response.ok) {
    const problem = await parseProblem(response);
    const error = new ApiError(response.status, problem);
    if (response.status === 401 && opts.notifyUnauthorized !== false) {
      window.dispatchEvent(new CustomEvent('parkit:unauthorized', { detail: error }));
    }
    throw error;
  }

  switch (opts.as) {
    case 'response': return response;
    case 'blob': return response.blob();
    case 'text': return response.text();
    default: {
      if (response.status === 204) return null;
      const type = response.headers.get('Content-Type') || '';
      if (!type.includes('json')) return null;
      return response.json();
    }
  }
}

async function parseProblem(response) {
  const type = response.headers.get('Content-Type') || '';
  if (!type.includes('json')) return {};
  try { return await response.json(); } catch { return {}; }
}

export const api = {
  get: (path, opts) => request('GET', path, opts),
  post: (path, body, opts = {}) => request('POST', path, { ...opts, body }),
  put: (path, body, opts = {}) => request('PUT', path, { ...opts, body }),
  delete: (path, opts) => request('DELETE', path, opts),
};

export default api;
