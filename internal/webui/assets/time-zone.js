// Display conversion only: transport, persistence, expiry and exports keep UTC.
// See docs/time-display.md for server/device scope and the canonical design system.
const FerryTimeDisplay = (() => {
  const identifier = value => typeof value === 'string' && value.length <= 255 &&
    (value === 'UTC' || /^[A-Za-z0-9_+-]+(?:\/[A-Za-z0-9_+-]+)+$/.test(value));
  function supported(value) {
    if (!identifier(value)) return false;
    try { new Intl.DateTimeFormat([], {timeZone:value}).format(0); return true; }
    catch { return false; }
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
  let zone = 'UTC';
  const formats = new Map();
  const styles = {
    time:{hour:'2-digit', minute:'2-digit'},
    date:{year:'numeric', month:'numeric', day:'numeric'},
    full:{year:'numeric', month:'numeric', day:'numeric', hour:'numeric', minute:'2-digit', second:'2-digit'},
    expiry:{dateStyle:'medium', timeStyle:'short'},
  };
  function format(raw, style = 'full', timeZone = zone, locale = []) {
    const date = raw instanceof Date ? raw : new Date(raw);
    if (!Number.isFinite(date.valueOf())) return 'Unknown time';
    const options = styles[style] || styles.full;
    const key = JSON.stringify([timeZone, style, locale]);
    if (!formats.has(key)) formats.set(key, new Intl.DateTimeFormat(locale, {...options, timeZone:supported(timeZone) ? timeZone : 'UTC'}));
    return formats.get(key).format(date);
  }
  function paint(element) {
    const raw = element.dataset.ferryInstant, style = element.dataset.ferryTimeStyle || 'full';
    element.textContent = (element.dataset.ferryTimePrefix || '') + format(raw, style) + (element.dataset.ferryTimeSuffix || '');
    if (element.dataset.ferryTimeTitle === 'true') element.title = format(raw) + ' · ' + zone;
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
    setZone(value) { zone = supported(value) ? value : 'UTC'; },
    get zone() { return zone; }};
})();

// One owner for Session, Settings and foreground polling. A PUT retires every
// older read; its exact expected value belongs to the Settings draft, not polling.
function createTimeZoneState({request, session, changed = () => {}, lostSession = () => {}, now = Date.now}) {
  let generation = 0, reading = null, writing = null, due = 0;
  let state = {zone:'UTC', status:'unknown', issue:''};
  const emit = () => changed({...state, writing:!!writing});
  function invalidate() { generation++; reading?.controller.abort(); reading = null; }
  function apply(zone) {
    if (!FerryTimeDisplay.identifier(zone)) throw new Error('Unexpected server response.');
    state = {zone, status:'ready', issue:''};
    due = now() + 15000;
  }
  function unavailable() {
    state = {zone:'UTC', status:'unavailable', issue:'Update the Ferry server to set a default timezone. UTC is used unless you choose a device time zone.'};
  }
  async function exchange(operation, options) {
    const deadline = settingsRequestDeadline(operation.identity);
    // settingsRequestDeadline already follows identity; combine the operation
    // cancellation separately so a retired read cannot outlive its timeout.
    const controller = new AbortController();
    const cancel = () => controller.abort();
    deadline.signal.addEventListener('abort', cancel, {once:true});
    operation.controller.signal.addEventListener('abort', cancel, {once:true});
    if (deadline.signal.aborted || operation.controller.signal.aborted) cancel();
    try {
      const response = await request('/api/v1/settings/time-zone', {cache:'no-store', ...options, signal:controller.signal});
      const data = response.ok ? await response.json() : null;
      controller.signal.throwIfAborted();
      return {status:response.status, ok:response.ok, data};
    } finally {
      deadline.finish();
      deadline.signal.removeEventListener('abort', cancel);
      operation.controller.signal.removeEventListener('abort', cancel);
    }
  }
  const current = operation => operation.identity === session() && !operation.identity.aborted &&
    !operation.controller.signal.aborted && operation.generation === generation;
  function refresh(force = false) {
    const identity = session();
    if (!identity || identity.aborted || writing) return Promise.resolve(null);
    if (reading) return reading.promise;
    if (!force && now() < due) return Promise.resolve(null);
    const operation = {identity, generation:++generation, controller:new AbortController()};
    reading = operation;
    operation.promise = (async () => {
      try {
        const response = await exchange(operation, {});
        if (!current(operation)) return null;
        if (response.status === 401) { lostSession(); return null; }
        if ([404,405].includes(response.status)) { unavailable(); emit(); return {...state}; }
        if (!response.ok) throw new Error('Could not refresh the default timezone.');
        const data = response.data;
        if (!current(operation)) return null;
        apply(data?.time_zone); emit(); return {...state};
      } catch (error) {
        if (current(operation)) {
          state.issue = state.status === 'ready' ? 'Could not refresh the default timezone. The last confirmed value is still in use.' :
            'Could not read the default timezone. UTC is used unless you choose a device time zone.';
          emit();
        }
        return null;
      } finally {
        if (reading === operation) { reading = null; due = now() + 15000; }
      }
    })();
    return operation.promise;
  }
  async function save(value, expected) {
    const identity = session();
    if (!identity || identity.aborted || writing || !FerryTimeDisplay.supported(value) || !FerryTimeDisplay.identifier(expected)) return null;
    invalidate();
    const operation = {identity, generation, controller:new AbortController()};
    writing = operation; emit();
    try {
      const response = await exchange(operation, {method:'PUT', headers:{'Content-Type':'application/json'},
        body:JSON.stringify({time_zone:value, expected_time_zone:expected})});
      if (!current(operation)) return null;
      if (response.status === 401) { lostSession(); return null; }
      if (response.status === 409) return {ok:false, message:'The default timezone changed on another device. Read the current value, then review and save again.'};
      if ([404,405].includes(response.status)) { unavailable(); emit(); return {ok:false, message:state.issue}; }
      if (!response.ok) throw new Error();
      const data = response.data;
      if (!current(operation)) return null;
      if (data?.time_zone !== value) throw new Error();
      invalidate(); apply(value); emit();
      return {ok:true, zone:value};
    } catch {
      if (current(operation)) return {ok:false, message:'Could not confirm the change. Read the current value before saving again.'};
      return null;
    } finally {
      if (writing === operation) { writing = null; emit(); }
    }
  }
  return {refresh, save,
    get state() { return {...state, writing:!!writing}; },
    connect(value) {
      invalidate(); writing?.controller.abort(); writing = null; due = 0;
      state = {zone:'UTC', status:'unknown', issue:''};
      if (FerryTimeDisplay.identifier(value)) apply(value);
      else unavailable();
      emit();
    },
    disconnect() {
      invalidate(); writing?.controller.abort(); writing = null; due = 0;
      state = {zone:'UTC', status:'unknown', issue:''}; emit();
    }};
}

if (typeof module !== 'undefined') module.exports = {FerryTimeDisplay, createTimeZoneState};
