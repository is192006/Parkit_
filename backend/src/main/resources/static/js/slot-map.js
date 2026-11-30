/**
 * Visual slot map for the admin dashboard: every slot as a tile, coloured by its
 * state right now. Built from existing ADMIN endpoints only (no backend change):
 *   GET /api/admin/slots?page&size                 -> every slot (number, type, ACTIVE/INACTIVE)
 *   GET /api/admin/reports/occupancy               -> occupiedSlots (parked now), passed in by the caller
 *   GET /api/admin/bookings?status=PENDING_PAYMENT -> unexpired payment holds (slot number)
 *   GET /api/admin/slots/{id}/blocks               -> blocks; one covering now marks the slot blocked
 * State precedence: parked > inactive > blocked > held > free. A vehicle parked in a
 * blocked or inactive slot still shows as parked (flagged "outside capacity").
 */
import { api } from './api.js';
import { el, icon } from './ui.js';
import { time, dateTime } from './format.js';
import { TYPE_LABEL, adminUrls } from './admin-common.js';

// Same validated palette as the reports page, plus amber for holds. Every state also
// has its own icon, so colour is never the only cue.
export const SLOT_MAP_STATES = [
  { key: 'free', label: 'Free', color: '#059669', iconName: 'check-lg' },
  { key: 'held', label: 'Held (awaiting payment)', color: '#B45309', iconName: 'hourglass-split' },
  { key: 'parked', label: 'Parked', color: '#2563EB', iconName: 'car-front-fill' },
  { key: 'blocked', label: 'Blocked', color: '#7C3AED', iconName: 'slash-circle' },
  { key: 'inactive', label: 'Inactive', color: '#94A3B8', iconName: 'dash-lg' },
];
const STATE = Object.fromEntries(SLOT_MAP_STATES.map((s) => [s.key, s]));
const PAGE_SIZE = 200;
const BLOCK_CONCURRENCY = 6;

async function allSlots() {
  const slots = [];
  for (let page = 0; ; page += 1) {
    const res = await api.get('/api/admin/slots', { query: { page, size: PAGE_SIZE, sort: 'sortOrder,asc' } });
    slots.push(...res.content);
    if (page + 1 >= res.totalPages) return slots;
  }
}

async function activeHolds(now) {
  const res = await api.get('/api/admin/bookings', { query: { status: 'PENDING_PAYMENT', size: PAGE_SIZE } });
  return res.content.filter((r) => r.booking.slotNumber && (!r.booking.holdExpiresAt || new Date(r.booking.holdExpiresAt) > now));
}

/** Map of slotId -> the block covering `now`, fetched a few slots at a time. */
async function blocksNow(slots, now) {
  const result = new Map();
  const queue = slots.filter((s) => s.operationalStatus === 'ACTIVE');
  async function worker() {
    while (queue.length) {
      const slot = queue.shift();
      const blocks = await api.get(`/api/admin/slots/${slot.id}/blocks`);
      const hit = blocks.find((b) => b.active && new Date(b.startTime) <= now && now < new Date(b.endTime));
      if (hit) result.set(slot.id, hit);
    }
  }
  await Promise.all(Array.from({ length: BLOCK_CONCURRENCY }, worker));
  return result;
}

/** Loads everything and returns one entry per slot with its current state. */
export async function loadSlotMap(occupancy) {
  const now = new Date();
  const slots = await allSlots();
  const [holds, blocks] = await Promise.all([activeHolds(now), blocksNow(slots, now)]);
  const parked = new Map((occupancy?.occupiedSlots || []).map((o) => [o.slotId, o]));
  const held = new Map(holds.map((h) => [h.booking.slotNumber, h]));

  return slots.map((slot) => {
    const p = parked.get(slot.id);
    const block = blocks.get(slot.id);
    const hold = held.get(slot.slotNumber);
    let state = 'free';
    if (p) state = 'parked';
    else if (slot.operationalStatus === 'INACTIVE') state = 'inactive';
    else if (block) state = 'blocked';
    else if (hold) state = 'held';
    return { slot, state, parked: p, block, hold };
  });
}

function describe(t) {
  const { slot, state } = t;
  const parts = [`Slot ${slot.slotNumber}`, STATE[state].label];
  if (t.parked) {
    parts.push(t.parked.registrationNumber, `booking ${t.parked.bookingReference}`);
    if (t.parked.overstaying) parts.push('overstaying');
    if (t.parked.outsideCapacity) parts.push('outside capacity (slot blocked or inactive)');
  }
  if (state === 'blocked' && t.block) parts.push(`until ${dateTime(t.block.endTime)}`, t.block.reason || '');
  if (state === 'held' && t.hold) {
    parts.push(t.hold.booking.registrationNumber, `hold until ${time(t.hold.booking.holdExpiresAt)}`);
  }
  return parts.filter(Boolean).join(' · ');
}

function tile(t) {
  const s = STATE[t.state];
  const ref = t.parked?.bookingReference || (t.state === 'held' ? t.hold?.booking.reference : null);
  const label = describe(t);
  const attrs = {
    class: `slot-tile state-${t.state}${t.parked?.overstaying ? ' is-overstaying' : ''}`,
    style: `--slot-color: ${s.color}`,
    title: label,
    'aria-label': label,
    dataset: { slotTile: t.slot.slotNumber, state: t.state },
  };
  const body = [
    el('span', { class: 'slot-tile-number' }, t.slot.slotNumber),
    el('span', { class: 'slot-tile-icon', 'aria-hidden': 'true' }, icon(t.parked?.overstaying ? 'alarm-fill' : s.iconName)),
    t.parked ? el('span', { class: 'slot-tile-plate' }, t.parked.registrationNumber) : null,
  ];
  return ref
    ? el('a', { ...attrs, href: adminUrls.booking(ref) }, body)
    : el('div', { ...attrs, role: 'img', tabindex: '0' }, body);
}

/** The map card: legend with counts, then one grid per vehicle type. */
export function slotMapCard(tiles) {
  const counts = Object.fromEntries(SLOT_MAP_STATES.map((s) => [s.key, 0]));
  tiles.forEach((t) => { counts[t.state] += 1; });
  const byType = new Map();
  tiles.forEach((t) => {
    const k = t.slot.vehicleType;
    if (!byType.has(k)) byType.set(k, []);
    byType.get(k).push(t);
  });

  return el('div', { class: 'card mb-4', dataset: { section: 'slot-map' } },
    el('div', { class: 'card-header' },
      el('h2', { class: 'card-title' }, 'Slot map'),
      el('span', { class: 'text-muted small fw-normal' }, `${tiles.length} slot${tiles.length === 1 ? '' : 's'} · live now`)),
    el('div', { class: 'card-body' },
      el('ul', { class: 'chart-legend slot-map-legend mb-3', 'aria-label': 'Slot states' },
        SLOT_MAP_STATES.map((s) => el('li', { dataset: { legend: s.key } },
          el('span', { class: 'legend-swatch', style: { background: s.color }, 'aria-hidden': 'true' }),
          `${s.label} `, el('strong', { class: 'tabular' }, String(counts[s.key])))),
        el('li', {}, icon('alarm-fill', 'text-negative'), ' Overstaying')),
      tiles.length === 0
        ? el('p', { class: 'text-muted mb-0' }, 'No slots are set up yet.')
        : [...byType.entries()].map(([type, list]) => el('section', { class: 'slot-map-group', dataset: { slotGroup: type } },
          el('h3', { class: 'h6 mb-2' }, `${TYPE_LABEL[type] || type} slots`, el('span', { class: 'text-muted fw-normal ms-2 small' }, String(list.length))),
          el('div', { class: 'slot-grid' }, list.map(tile))))));
}
