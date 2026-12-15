// Display conversion only: transport, persistence, expiry and exports keep UTC.
// See docs/time-display.md for local scope and the canonical design system.
const FerryTimeDisplay = (() => {
  const identifier = value => typeof value === 'string' && value.length <= 255 &&
    /^[A-Za-z0-9_+-]+(?:\/[A-Za-z0-9_+-]+)*$/.test(value);
  // Formatting runs per timestamp; probe each identifier once instead of building a formatter every call.
  const known = new Map();
  function supported(value) {
    if (!identifier(value)) return false;
    if (!known.has(value)) {
      try { new Intl.DateTimeFormat([], {timeZone:value}).format(0); known.set(value, true); }
      catch { known.set(value, false); }
    }
    return known.get(value);
  }
  const device = () => {
    const value = new Intl.DateTimeFormat().resolvedOptions().timeZone;
    return supported(value) ? value : 'UTC';
  };
  function catalog(...extra) {
    const listed = typeof Intl.supportedValuesOf === 'function' ? Intl.supportedValuesOf('timeZone') : [];
    return [...new Set(['UTC', device(), ...listed, ...extra.filter(identifier)])].sort((a, b) =>
      a === 'UTC' ? -1 : b === 'UTC' ? 1 : a.localeCompare(b));
  }
  // A missing or unsupported override follows the OS; never cache its zone as a preference.
  let choice = null;
  const effective = () => supported(choice) ? choice : device();
  const formats = new Map();
  const styles = {
    time:{hour:'2-digit', minute:'2-digit'},
    date:{year:'numeric', month:'numeric', day:'numeric'},
    full:{year:'numeric', month:'numeric', day:'numeric', hour:'numeric', minute:'2-digit', second:'2-digit'},
    expiry:{dateStyle:'medium', timeStyle:'short'},
  };
  function format(raw, style = 'full', timeZone = effective(), locale = []) {
    const date = raw instanceof Date ? raw : new Date(raw);
    if (!Number.isFinite(date.valueOf())) return 'Unknown time';
    const options = styles[style] || styles.full;
    const resolved = supported(timeZone) ? timeZone : device();
    const key = JSON.stringify([resolved, style, locale]);
    if (!formats.has(key)) formats.set(key, new Intl.DateTimeFormat(locale, {...options, timeZone:resolved}));
    return formats.get(key).format(date);
  }
  function paint(element) {
    const raw = element.dataset.ferryInstant, style = element.dataset.ferryTimeStyle || 'full';
    element.textContent = (element.dataset.ferryTimePrefix || '') + format(raw, style) + (element.dataset.ferryTimeSuffix || '');
    if (element.dataset.ferryTimeTitle === 'true') element.title = format(raw) + ' · ' + effective();
  }
  function stamp(element, raw, style = 'full', {prefix = '', suffix = '', title = false} = {}) {
    element.dataset.ferryInstant = raw;
    element.dataset.ferryTimeStyle = style;
    element.dataset.ferryTimePrefix = prefix;
    element.dataset.ferryTimeSuffix = suffix;
    element.dataset.ferryTimeTitle = String(title);
    paint(element);
  }
  function refresh(root = document) {
    if (root.matches?.('[data-ferry-instant]')) paint(root);
    for (const element of root.querySelectorAll('[data-ferry-instant]')) paint(element);
  }
  return {identifier, supported, device, catalog, format, stamp, refresh,
    setZone(value) { choice = value; },
    get zone() { return effective(); }};
})();

if (typeof module !== 'undefined') module.exports = {FerryTimeDisplay};
