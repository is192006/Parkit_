/*
 * Light / dark theme. Loaded as a classic (blocking) script in <head>, right after
 * the stylesheets, so the saved theme applies before the first paint (no flash).
 * The choice is kept in localStorage; with no saved choice the OS setting is used.
 * Sets both data-theme (ParkIt tokens) and data-bs-theme (Bootstrap components).
 */
(function () {
  var KEY = 'parkit-theme';
  var root = document.documentElement;
  var media = window.matchMedia ? window.matchMedia('(prefers-color-scheme: dark)') : null;

  function saved() {
    try { var v = localStorage.getItem(KEY); return v === 'dark' || v === 'light' ? v : null; } catch (e) { return null; }
  }
  function current() { return saved() || (media && media.matches ? 'dark' : 'light'); }
  function apply(theme) {
    root.setAttribute('data-theme', theme);
    root.setAttribute('data-bs-theme', theme);
    root.style.colorScheme = theme;
    document.dispatchEvent(new CustomEvent('parkit:themechange', { detail: { theme: theme } }));
  }
  function set(theme) {
    try { localStorage.setItem(KEY, theme); } catch (e) { /* private mode: applies for this page only */ }
    apply(theme);
  }

  apply(current());
  if (media && media.addEventListener) media.addEventListener('change', function () { if (!saved()) apply(current()); });
  // Receipts and reports always print in light colours.
  window.addEventListener('beforeprint', function () { if (current() === 'dark') apply('light'); });
  window.addEventListener('afterprint', function () { apply(current()); });
  // Other open tabs follow a change made here.
  window.addEventListener('storage', function (e) { if (e.key === KEY) apply(current()); });

  window.ParkitTheme = {
    get: current,
    set: set,
    toggle: function () { set(current() === 'dark' ? 'light' : 'dark'); return current(); },
  };
}());
