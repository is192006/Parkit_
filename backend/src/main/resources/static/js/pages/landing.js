// Public landing page: facility details and current rates come from GET /api/facility
// (PublicFacilityResponse). If the visitor is already signed in, the calls to action
// point to their own portal.
import { api } from '../api.js';
import { currentUser, homeFor } from '../auth.js';
import { el, icon, emptyState, themeToggle } from '../ui.js';
import { money } from '../format.js';

const VEHICLE = {
  CAR: { label: 'Car', icon: 'car-front', note: 'Includes electric cars' },
  BIKE: { label: 'Bike', icon: 'bicycle', note: 'Two-wheelers' },
};

document.querySelector('[data-public-nav]')?.prepend(themeToggle());
document.querySelectorAll('[data-year]').forEach((n) => { n.textContent = String(new Date().getFullYear()); });

async function showFacility() {
  const pricing = document.querySelector('[data-pricing]');
  try {
    const f = await api.get('/api/facility', { notifyUnauthorized: false });
    document.querySelectorAll('[data-facility-name]').forEach((n) => { n.textContent = f.facilityName; });
    document.querySelector('[data-facility-hours]').textContent = f.open24Hours
      ? '24 hours' : `${f.openingTime.slice(0, 5)}–${f.closingTime.slice(0, 5)}`;
    const rates = f.rates || [];
    const lowest = rates.map((r) => Number(r.hourlyRate)).filter(Number.isFinite).sort((a, b) => a - b)[0];
    document.querySelector('[data-rate-from]').textContent = lowest != null ? money(lowest).replace(/\.00$/, '') : '—';

    pricing.replaceChildren(...rates.map((r) => {
      const v = VEHICLE[r.vehicleType] || { label: r.vehicleType, icon: 'p-square', note: '' };
      return el('div', { class: 'col-md-6' }, el('div', { class: 'card price-card h-100' }, el('div', { class: 'card-body p-4' },
        el('div', { class: 'd-flex align-items-center gap-3 mb-3' },
          el('span', { class: 'feature-icon mb-0' }, icon(v.icon)),
          el('div', {}, el('h3', { class: 'h5 mb-0' }, v.label), el('div', { class: 'text-muted small' }, v.note))),
        el('div', { class: 'price' }, money(r.hourlyRate), el('small', {}, ' / hour')),
        el('div', { class: 'text-muted' }, `${money(r.dailyRate)} for each full 24 hours`))));
    }));
  } catch {
    pricing.replaceChildren(el('div', { class: 'col-12' }, el('div', { class: 'card' },
      emptyState({ icon: 'cloud-slash', title: 'Pricing is unavailable right now', text: 'Please refresh the page in a moment.' }))));
  }
}

async function showAccountActions() {
  try {
    const user = await currentUser();
    if (!user) return;
    const home = homeFor(user.role);
    document.querySelectorAll('[data-signed-out]').forEach((n) => n.classList.add('d-none'));
    document.querySelectorAll('[data-signed-in]').forEach((n) => { n.classList.remove('d-none'); n.setAttribute('href', home); });
  } catch {
    // Signed-out view stays.
  }
}

showFacility();
showAccountActions();
