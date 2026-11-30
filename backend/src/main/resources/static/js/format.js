/**
 * Display formatting. All facility times are shown in Asia/Kolkata (BR-28),
 * whatever the browser's own time zone; money is Indian rupees.
 */

export const FACILITY_ZONE = 'Asia/Kolkata';
const LOCALE = 'en-IN';

const moneyFmt = new Intl.NumberFormat(LOCALE, { style: 'currency', currency: 'INR', minimumFractionDigits: 2 });
const dateFmt = new Intl.DateTimeFormat(LOCALE, { timeZone: FACILITY_ZONE, day: 'numeric', month: 'short', year: 'numeric' });
const timeFmt = new Intl.DateTimeFormat(LOCALE, { timeZone: FACILITY_ZONE, hour: 'numeric', minute: '2-digit', hour12: true });
const dateTimeFmt = new Intl.DateTimeFormat(LOCALE, {
  timeZone: FACILITY_ZONE, day: 'numeric', month: 'short', year: 'numeric', hour: 'numeric', minute: '2-digit', hour12: true,
});
const isoPartsFmt = new Intl.DateTimeFormat('en-CA', {
  timeZone: FACILITY_ZONE, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
});

function toDate(value) {
  if (value == null || value === '') return null;
  const d = value instanceof Date ? value : new Date(value);
  return Number.isNaN(d.getTime()) ? null : d;
}

/** ₹1,234.50 — accepts numbers or the API's decimal strings. */
export function money(value) {
  if (value == null || value === '') return '—';
  const n = typeof value === 'number' ? value : Number(value);
  return Number.isFinite(n) ? moneyFmt.format(n) : '—';
}

/** "19 Nov 2026" in facility time. Accepts an ISO instant, a Date, or a plain "YYYY-MM-DD". */
export function date(value) {
  if (typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value)) {
    const [y, m, d] = value.split('-').map(Number);
    return new Intl.DateTimeFormat(LOCALE, { timeZone: 'UTC', day: 'numeric', month: 'short', year: 'numeric' })
      .format(new Date(Date.UTC(y, m - 1, d)));
  }
  const d = toDate(value);
  return d ? dateFmt.format(d) : '—';
}

/** "9:30 am" in facility time. */
export function time(value) {
  const d = toDate(value);
  return d ? timeFmt.format(d) : '—';
}

/** "19 Nov 2026, 9:30 am" in facility time. */
export function dateTime(value) {
  const d = toDate(value);
  return d ? dateTimeFmt.format(d) : '—';
}

/** "19 Nov 2026, 9:30 am – 11:30 am" (end date shown only when it differs). */
export function dateTimeRange(start, end) {
  const s = toDate(start);
  const e = toDate(end);
  if (!s || !e) return '—';
  return dateFmt.format(s) === dateFmt.format(e)
    ? `${dateTimeFmt.format(s)} – ${timeFmt.format(e)}`
    : `${dateTimeFmt.format(s)} – ${dateTimeFmt.format(e)}`;
}

/** Facility-local "YYYY-MM-DDTHH:mm" for an instant (value format of datetime-local inputs and API requests). */
export function toFacilityLocalInput(value) {
  const d = toDate(value);
  if (!d) return '';
  const p = Object.fromEntries(isoPartsFmt.formatToParts(d).map((x) => [x.type, x.value]));
  return `${p.year}-${p.month}-${p.day}T${p.hour}:${p.minute}`;
}

/** Facility-local "YYYY-MM-DD" for today (or a given instant). */
export function facilityDate(value = new Date()) {
  return toFacilityLocalInput(value).slice(0, 10);
}

/** "2 h 15 min", "45 min", "3 d 4 h". */
export function duration(minutes) {
  if (minutes == null || !Number.isFinite(Number(minutes))) return '—';
  let m = Math.max(0, Math.round(Number(minutes)));
  const d = Math.floor(m / 1440); m -= d * 1440;
  const h = Math.floor(m / 60); m -= h * 60;
  const parts = [];
  if (d) parts.push(`${d} d`);
  if (h) parts.push(`${h} h`);
  if (m || parts.length === 0) parts.push(`${m} min`);
  return parts.join(' ');
}

/** "04:59" countdown for a number of milliseconds (never negative). */
export function countdown(ms) {
  const total = Math.max(0, Math.ceil(ms / 1000));
  const mm = String(Math.floor(total / 60)).padStart(2, '0');
  const ss = String(total % 60).padStart(2, '0');
  return `${mm}:${ss}`;
}

/** Initials for an avatar: "Asha Rao" -> "AR". */
export function initials(name) {
  const words = String(name || '').trim().split(/\s+/).filter(Boolean);
  if (words.length === 0) return '?';
  return (words[0][0] + (words.length > 1 ? words[words.length - 1][0] : '')).toUpperCase();
}

/** "PAYMENT_EXPIRED" -> "Payment expired". */
export function enumLabel(value) {
  if (!value) return '—';
  const s = String(value).replace(/_/g, ' ').toLowerCase();
  return s.charAt(0).toUpperCase() + s.slice(1);
}

/** Display label and tone for every status the API returns (badge colours). */
const STATUS = {
  // BookingStatus
  PENDING_PAYMENT: ['Awaiting payment', 'warning'],
  CONFIRMED: ['Confirmed', 'info'],
  CHECKED_IN: ['Checked in', 'success'],
  COMPLETED: ['Completed', 'neutral'],
  CANCELLED: ['Cancelled', 'danger'],
  PAYMENT_EXPIRED: ['Payment expired', 'neutral'],
  NO_SHOW: ['No-show', 'danger'],
  // PaymentStatus / RefundStatus
  PENDING: ['Pending', 'warning'],
  SUCCESS: ['Successful', 'success'],
  FAILED: ['Failed', 'danger'],
  // SlotStatus
  ACTIVE: ['Active', 'success'],
  INACTIVE: ['Inactive', 'neutral'],
  // BookingRecordType (history)
  PAYMENT_HOLD: ['Payment hold', 'warning'],
  ABANDONED_PAYMENT: ['Abandoned', 'neutral'],
  // Extra UI states
  BLOCKED: ['Blocked', 'violet'],
  OVERSTAY: ['Overstay', 'danger'],
  WAITING: ['Reassignment wait', 'violet'],
};

export function statusInfo(status) {
  const hit = STATUS[status];
  return hit ? { label: hit[0], tone: hit[1] } : { label: enumLabel(status), tone: 'neutral' };
}

export const KNOWN_STATUSES = Object.freeze(Object.keys(STATUS));

/**
 * A facility-local wall-clock value from the API (Java LocalDateTime such as
 * "2026-11-21T08:00" or "2026-11-21T08:00:00") as a Date. IST has no daylight
 * saving, so the fixed +05:30 offset is exact.
 */
export function fromFacilityLocal(value) {
  if (!value) return null;
  const s = String(value);
  const withSeconds = /T\d{2}:\d{2}$/.test(s) ? `${s}:00` : s;
  const d = new Date(`${withSeconds}+05:30`);
  return Number.isNaN(d.getTime()) ? null : d;
}

/**
 * Adds minutes to a facility-local "YYYY-MM-DDTHH:mm" string and returns the same format
 * (wall-clock arithmetic in IST; used only to pre-fill the end-time input).
 */
export function addMinutesLocal(local, minutes) {
  const d = fromFacilityLocal(local);
  return d ? toFacilityLocalInput(new Date(d.getTime() + minutes * 60000)) : '';
}
