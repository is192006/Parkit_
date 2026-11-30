/**
 * Application shell: sidebar (Bootstrap offcanvas below the lg breakpoint, fixed
 * column above it), top bar, and user menu. Customer and admin navigation are
 * separate configurations; a page names its portal and active item:
 *
 *   <body class="app-booting" data-portal="customer" data-page="dashboard" data-title="Dashboard">
 *     <div class="app-layout"><div class="app-main"><main id="main">…</main></div></div>
 *
 *   import { bootPortal } from '/js/shell.js';
 *   const user = await bootPortal();   // auth guard + shell
 */
import { requireRole, logout, ROLES, HOME } from './auth.js';
import { api } from './api.js';
import { el, icon, toast, themeToggle } from './ui.js';
import { initials } from './format.js';

export const NAV = Object.freeze({
  customer: {
    role: ROLES.CUSTOMER,
    label: 'Customer',
    sections: [
      { title: null, items: [
        { id: 'dashboard', label: 'Dashboard', icon: 'house', href: HOME.CUSTOMER },
        { id: 'book', label: 'Book parking', icon: 'plus-circle', href: '/customer/book.html' },
        { id: 'bookings', label: 'My bookings', icon: 'calendar-check', href: '/customer/bookings.html' },
      ] },
      { title: 'Account', items: [
        { id: 'vehicles', label: 'Vehicles', icon: 'car-front', href: '/customer/vehicles.html' },
        { id: 'profile', label: 'Profile', icon: 'person', href: '/customer/profile.html' },
      ] },
    ],
    cta: { label: 'Book parking', icon: 'plus-lg', href: '/customer/book.html' },
    menu: [
      { label: 'Profile', icon: 'person', href: '/customer/profile.html' },
      { label: 'Vehicles', icon: 'car-front', href: '/customer/vehicles.html' },
    ],
  },
  admin: {
    role: ROLES.ADMIN,
    label: 'Admin',
    sections: [
      { title: null, items: [
        { id: 'dashboard', label: 'Dashboard', icon: 'speedometer2', href: HOME.ADMIN },
        { id: 'desk', label: 'Arrival desk', icon: 'qr-code-scan', href: '/admin/desk.html' },
      ] },
      { title: 'Operations', items: [
        { id: 'bookings', label: 'Bookings', icon: 'journal-text', href: '/admin/bookings.html' },
        { id: 'slots', label: 'Slots', icon: 'p-square', href: '/admin/slots.html' },
        { id: 'customers', label: 'Customers', icon: 'people', href: '/admin/customers.html' },
        { id: 'settings', label: 'Rates & settings', icon: 'sliders', href: '/admin/settings.html' },
      ] },
      { title: 'Insights', items: [
        { id: 'reports', label: 'Reports', icon: 'bar-chart-line', href: '/admin/reports.html' },
        { id: 'audit', label: 'Audit log', icon: 'shield-check', href: '/admin/audit.html' },
      ] },
    ],
    cta: null,
    menu: [],
  },
});

const SIDEBAR_ID = 'app-sidebar';

function brand(portalLabel, href) {
  return el('a', { class: 'brand', href },
    el('span', { class: 'brand-mark', 'aria-hidden': 'true' }, 'P'),
    el('span', {}, 'ParkIt', el('span', { class: 'brand-portal' }, portalLabel)));
}

function sidebar(cfg, active, { demo }) {
  const nav = el('nav', { class: 'sidebar-nav', 'aria-label': `${cfg.label} navigation` },
    cfg.sections.map((section) => {
      const headingId = section.title ? `nav-${section.title.toLowerCase().replace(/\W+/g, '-')}` : null;
      return [
        section.title ? el('div', { class: 'sidebar-section', id: headingId }, section.title) : null,
        el('ul', { 'aria-labelledby': headingId },
          section.items.map((item) => el('li', {},
            el('a', {
              class: `sidebar-link${item.id === active ? ' active' : ''}`,
              href: item.href,
              'aria-current': item.id === active ? 'page' : null,
              dataset: { nav: item.id },
              onclick: demo ? (e) => { e.preventDefault(); toast(`“${item.label}” — navigation preview only.`); } : null,
            }, icon(item.icon), el('span', {}, item.label))))),
      ];
    }));

  const facility = el('div', { class: 'sidebar-footer' },
    el('div', { class: 'fw-semibold text-white', dataset: { facilityName: '' } }, 'ParkIt facility'),
    el('div', { class: 'text-sidebar-muted', dataset: { facilityHours: '' } }, ''));

  return el('aside', {
    id: SIDEBAR_ID, class: 'app-sidebar offcanvas-lg offcanvas-start', tabindex: '-1', 'aria-label': 'Sidebar',
  },
  el('div', { class: 'offcanvas-header d-lg-none' },
    brand(cfg.label, cfg === NAV.admin ? HOME.ADMIN : HOME.CUSTOMER),
    el('button', { type: 'button', class: 'btn-close', 'data-bs-dismiss': 'offcanvas', 'data-bs-target': `#${SIDEBAR_ID}`, 'aria-label': 'Close navigation' })),
  el('div', { class: 'offcanvas-body' },
    el('div', { class: 'sidebar-brand d-none d-lg-block' }, brand(cfg.label, cfg === NAV.admin ? HOME.ADMIN : HOME.CUSTOMER)),
    nav,
    facility));
}

function userMenu(cfg, user, { demo }) {
  const signOut = el('button', {
    type: 'button', class: 'dropdown-item', dataset: { action: 'logout' },
    onclick: async () => {
      if (demo) { toast('Sign out is disabled in the style guide.'); return; }
      await logout();
    },
  }, icon('box-arrow-right'), 'Sign out');

  return el('div', { class: 'dropdown' },
    el('button', {
      type: 'button', class: 'user-menu-toggle', 'data-bs-toggle': 'dropdown', 'aria-expanded': 'false',
      'aria-label': `Account menu for ${user.name}`,
    },
    el('span', { class: `avatar${cfg === NAV.admin ? ' avatar-accent' : ''}`, 'aria-hidden': 'true' }, initials(user.name)),
    el('span', { class: 'user-name d-none d-md-inline' }, user.name),
    icon('chevron-down', 'small text-muted d-none d-md-inline')),
    el('ul', { class: 'dropdown-menu dropdown-menu-end' },
      el('li', {}, el('div', { class: 'dropdown-header' },
        el('div', { class: 'fw-semibold' }, user.name),
        el('div', { class: 'text-muted small' }, user.email || ''),
        el('span', { class: 'status-badge tone-neutral mt-2' }, cfg.label))),
      el('li', {}, el('hr', { class: 'dropdown-divider' })),
      cfg.menu.map((m) => el('li', {}, el('a', {
        class: 'dropdown-item', href: m.href,
        onclick: demo ? (e) => { e.preventDefault(); toast(`“${m.label}” — navigation preview only.`); } : null,
      }, icon(m.icon), m.label))),
      cfg.menu.length ? el('li', {}, el('hr', { class: 'dropdown-divider' })) : null,
      el('li', {}, signOut)));
}

function topbar(cfg, user, title, { demo }) {
  return el('header', { class: 'app-topbar' },
    el('button', {
      type: 'button', class: 'btn btn-ghost btn-icon d-lg-none',
      'data-bs-toggle': 'offcanvas', 'data-bs-target': `#${SIDEBAR_ID}`, 'aria-controls': SIDEBAR_ID,
      'aria-label': 'Open navigation',
    }, icon('list', 'fs-4')),
    el('span', { class: 'topbar-title' }, title || ''),
    el('div', { class: 'topbar-actions' },
      cfg.cta ? el('a', {
        class: 'btn btn-accent btn-sm d-none d-sm-inline-flex', href: cfg.cta.href,
        onclick: demo ? (e) => { e.preventDefault(); toast('Booking flow arrives in a later phase.'); } : null,
      }, icon(cfg.cta.icon), cfg.cta.label) : null,
      themeToggle(),
      userMenu(cfg, user, { demo })));
}

async function loadFacility(root) {
  try {
    const f = await api.get('/api/facility', { notifyUnauthorized: false });
    const name = root.querySelector('[data-facility-name]');
    const hours = root.querySelector('[data-facility-hours]');
    // PublicFacilityResponse: facilityName, openingTime, closingTime ("HH:mm[:ss]"), open24Hours
    if (f?.facilityName && name) name.textContent = f.facilityName;
    if (hours && f) {
      hours.textContent = f.open24Hours ? 'Open 24 hours'
        : (f.openingTime && f.closingTime ? `${f.openingTime.slice(0, 5)} – ${f.closingTime.slice(0, 5)}` : '');
    }
  } catch {
    // Decorative only; the shell works without it.
  }
}

/**
 * Builds the shell around the page's <main>. Idempotent per page.
 * @param {{portal: 'customer'|'admin', active?: string, title?: string, user: object, demo?: boolean}} opts
 */
let lastShell = null;

/** Re-renders the shell with updated user details (e.g. after a profile change). */
export function updateShellUser(user) {
  if (lastShell) mountShell({ ...lastShell, user });
}

export function mountShell({ portal, active, title, user, demo = false }) {
  lastShell = { portal, active, title, user, demo };
  const cfg = NAV[portal];
  if (!cfg) throw new Error(`Unknown portal: ${portal}`);
  const layout = document.querySelector('.app-layout');
  const main = layout.querySelector('.app-main');
  layout.querySelector(`#${SIDEBAR_ID}`)?.remove();
  main.querySelector('.app-topbar')?.remove();

  document.body.classList.remove('portal-customer', 'portal-admin');
  document.body.classList.add(`portal-${portal}`);
  layout.prepend(sidebar(cfg, active, { demo }));
  main.prepend(topbar(cfg, user, title, { demo }));

  if (!document.querySelector('.skip-link')) {
    document.body.prepend(el('a', { class: 'skip-link', href: '#main' }, 'Skip to main content'));
  }
  // Close the mobile drawer when a nav link is chosen (same-page links / demo).
  const drawer = document.getElementById(SIDEBAR_ID);
  layout.querySelectorAll('.sidebar-link').forEach((a) => a.addEventListener('click', () => {
    window.bootstrap.Offcanvas.getInstance(drawer)?.hide();
  }));
  // Return keyboard focus to the menu button when the drawer closes (Escape, close button).
  drawer.addEventListener('hidden.bs.offcanvas', () => {
    if (!document.activeElement || document.activeElement === document.body || drawer.contains(document.activeElement)) {
      main.querySelector(`[aria-controls="${SIDEBAR_ID}"]`)?.focus();
    }
  });
  loadFacility(layout);
  document.body.classList.remove('app-booting');
  return layout;
}

/** Auth guard + shell for a portal page, driven by <body data-portal data-page data-title>. */
export async function bootPortal() {
  const { portal, page, title } = document.body.dataset;
  const cfg = NAV[portal];
  const user = await requireRole(cfg.role);
  mountShell({ portal, active: page, title: title || document.title.split('·')[0].trim(), user });
  return user;
}
