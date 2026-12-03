// The server-wide maximum file size: how the apps show, type and slide it.
// Android and iOS apply the same rules. Units are binary, labeled as the app
// labels file sizes (1 KB = 1024 B), and the slider is logarithmic so the
// whole range from 1 B to FerryFileLimit.maxBytes stays usable.
const FileLimitFormat = (() => {
  const units = [['B', 1], ['KB', 1024], ['MB', 1024 ** 2], ['GB', 1024 ** 3]];
  const max = FerryFileLimit.maxBytes;
  const valid = bytes => Number.isSafeInteger(bytes) && bytes >= 1 && bytes <= max;
  const unitFor = bytes => units.findLast(([, size]) => bytes >= size) || units[0];
  return Object.freeze({
    units: units.map(([name]) => name),
    valid,
    // Largest unit with a value of at least 1, at most two decimals.
    format(bytes) {
      const [name, size] = unitFor(bytes);
      return `${Number((bytes / size).toFixed(2))} ${name}`;
    },
    // For the field: the largest unit that holds the value exactly.
    editable(bytes) {
      const [name, size] = units.findLast(([, size]) => bytes % size === 0);
      return {number: String(bytes / size), unit: name};
    },
    parse(text, unit) {
      const size = units.find(([name]) => name === unit)?.[1], trimmed = String(text).trim();
      if (!size || !/^[0-9]+(\.[0-9]+)?$/.test(trimmed)) return null;
      const bytes = Math.round(Number(trimmed) * size);
      return valid(bytes) ? bytes : null;
    },
    // A slider fraction in [0, 1] maps to max ** fraction, rounded to a whole
    // number of its own unit so the field shows it exactly.
    at(fraction) {
      const raw = max ** Math.min(1, Math.max(0, fraction)), [, size] = unitFor(raw);
      return Math.min(max, Math.max(1, Math.round(raw / size) * size));
    },
    fraction: bytes => Math.log(bytes) / Math.log(max),
  });
})();

// Settings row for the limit. Moving the slider or typing never writes; Save
// does, bound to the value last read from the server (409 if another device
// changed it meanwhile). applied() receives every value the server confirms.
function createFileLimitSettings({form, request, active, session, lostSession, applied, writeSignal}) {
  const $ = id => form.querySelector('#file-limit-' + id);
  const slider = $('slider'), field = $('value'), unit = $('unit'), save = $('save');
  const current = $('current'), status = $('status'), retry = $('retry');
  const steps = Number(slider.max);
  const range = `Enter a size from 1 B to ${FileLimitFormat.format(FerryFileLimit.maxBytes)}.`;
  let confirmed = null, draft = null, visit = null, pendingWrite = null;

  function updateSave() {
    save.disabled = confirmed === null || pendingWrite !== null || draft === null || draft === confirmed;
  }
  function place(bytes) {
    slider.value = String(Math.round(FileLimitFormat.fraction(bytes) * steps));
    slider.setAttribute('aria-valuetext', FileLimitFormat.format(bytes));
  }
  function show(bytes) {
    const {number, unit: name} = FileLimitFormat.editable(bytes);
    field.value = number;
    unit.value = name;
    field.setCustomValidity('');
    place(bytes);
  }
  function render(bytes, message, failed = false) {
    confirmed = bytes;
    for (const control of [slider, field, unit]) control.disabled = bytes === null;
    current.textContent = bytes === null ? '' : `Current maximum: ${FileLimitFormat.format(bytes)} per file.`;
    if (bytes !== null) {
      draft = bytes;
      show(bytes);
      applied(bytes);
    }
    status.textContent = message;
    retry.hidden = !failed;
    updateSave();
  }
  function clear() {
    visit?.abort();
    visit = null;
    draft = null;
    render(null, '');
  }
  // sent is the value a PUT asked for; reads leave it undefined.
  async function exchange(view, options, message, sent) {
    const owner = session(), live = () => !view.aborted && !options.signal.aborted && active() && session() === owner;
    const deadline = settingsRequestDeadline(options.signal);
    const failed = detail => render(null, `Could not confirm the maximum file size. ${detail}`, true);
    const applyOutsideVisit = bytes => {
      if (sent !== undefined && bytes === sent && FileLimitFormat.valid(bytes) &&
          session() === owner && !options.signal.aborted) applied(bytes);
    };
    try {
      const response = await request('/api/v1/settings/file-limit', {cache: 'no-store', ...options, signal: deadline.signal});
      if (!live()) {
        // Leaving Settings does not undo a confirmed change: local checks still follow it.
        if (sent !== undefined && response.ok && session() === owner) {
          const {max_file_bytes: bytes} = await response.json();
          applyOutsideVisit(bytes);
        }
        return;
      }
      if (response.status === 401) { lostSession(); return; }
      if (response.status === 409) {
        // Never replay the write: show the value the other device saved.
        deadline.finish();
        await exchange(view, {signal: view}, 'The maximum file size was changed on another device. Review it and save again.');
        return;
      }
      if (response.status === 404 && !options.method) return render(null, 'This server does not support changing the maximum file size.');
      if (!response.ok) return failed(`Server returned HTTP ${response.status}.`);
      const {max_file_bytes: bytes} = await response.json();
      if (!live()) { applyOutsideVisit(bytes); return; }
      if (!FileLimitFormat.valid(bytes) || (sent !== undefined && bytes !== sent)) return failed('Unexpected server response.');
      render(bytes, message);
    } catch {
      // A failed PUT may have reached the server. Retry reads; it never replays a write.
      if (live()) failed(deadline.timedOut ? 'The request timed out. Read the current value before trying again.' : 'Check the connection and retry.');
    } finally {
      deadline.finish();
    }
  }
  async function load() {
    clear();
    if (!active()) return;
    const view = (visit = new AbortController()).signal;
    status.textContent = 'Checking the maximum file size…';
    // Leaving Settings cancels a read, not a submitted change. On return, read after it settles.
    if (pendingWrite) await pendingWrite;
    if (!view.aborted && active()) await exchange(view, {signal: view}, '');
  }
  async function submit() {
    if (!active() || pendingWrite || confirmed === null || draft === null || draft === confirmed) return;
    const view = visit?.signal;
    if (!view) return;
    const sent = draft, body = JSON.stringify({max_file_bytes: sent, expected_max_file_bytes: confirmed});
    // Disabling the focused control drops keyboard focus to the page; it returns when the write settles.
    const hadFocus = form.contains(document.activeElement);
    for (const control of [slider, field, unit]) control.disabled = true;
    status.textContent = 'Saving the maximum file size…';
    const write = pendingWrite = exchange(view, {method: 'PUT', headers: {'Content-Type': 'application/json'}, body, signal: writeSignal()},
      `Saved. New uploads to this server can be up to ${FileLimitFormat.format(sent)}.`, sent);
    updateSave();
    await write;
    if (pendingWrite === write) pendingWrite = null;
    updateSave();
    if (hadFocus && !form.contains(document.activeElement) && !field.disabled) field.focus();
  }
  function typed() {
    const bytes = FileLimitFormat.parse(field.value, unit.value);
    draft = bytes;
    field.setCustomValidity(bytes === null ? range : '');
    status.textContent = bytes === null ? range : '';
    if (bytes !== null) place(bytes);
    updateSave();
  }
  slider.addEventListener('input', () => {
    draft = FileLimitFormat.at(Number(slider.value) / steps);
    const {number, unit: name} = FileLimitFormat.editable(draft);
    field.value = number;
    unit.value = name;
    field.setCustomValidity('');
    slider.setAttribute('aria-valuetext', FileLimitFormat.format(draft));
    status.textContent = '';
    updateSave();
  });
  field.addEventListener('input', typed);
  unit.addEventListener('change', typed);
  form.addEventListener('submit', event => { event.preventDefault(); void submit(); });
  retry.addEventListener('click', load);
  return {load, clear, disconnect() { clear(); pendingWrite = null; }};
}
