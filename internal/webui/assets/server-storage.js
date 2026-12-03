// The meter describes the server volume, not Ferry's own files or the current timeline.
const storageStops = [[50,[33,119,222]], [60,[166,104,196]], [68,[220,168,54]],
  [74,[224,174,36]], [80,[223,170,17]], [95,[220,64,81]]];
function storageColor(used) {
  const i = storageStops.findIndex(([at]) => used <= at);
  if (i <= 0) return `rgb(${storageStops[i === 0 ? 0 : storageStops.length - 1][1]})`;
  const [low, a] = storageStops[i - 1], [high, b] = storageStops[i];
  return `rgb(${a.map((v, j) => Math.round(v + (b[j] - v) * (used - low) / (high - low)))})`;
}
function storageSample(data) {
  const {available_bytes: available, total_bytes: total} = data || {};
  if (!Number.isSafeInteger(available) || !Number.isSafeInteger(total) || available < 0 || total <= 0 || available > total) return null;
  return {available, total, used: 100 * (total - available) / total};
}
function storageSize(bytes) {
  const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
  let i = 0;
  while (bytes >= 1000 && i < units.length - 1) { bytes /= 1000; i++; }
  return `${Number(bytes.toFixed(1))} ${units[i]}`;
}

// Driven by Ferry's existing foreground checks/poll. Restyling, hovering and frequent
// hide/show or network events must not generate a stream of reads. An explicit new
// session (including re-enabling the preference) starts with a fresh budget.
function createStoragePoll({session, visible, request, paint, now = () => performance.now()}) {
  let owner = null, pending = null, due = 0, known = false;
  function display(sample) {
    if (sample || known) paint(sample);
    known = !!sample;
  }
  function cancel() {
    if (pending) { clearTimeout(pending.timer); pending.controller.abort(); pending = null; }
  }
  function invalidate() { cancel(); display(null); }
  function clear() { invalidate(); owner = null; due = 0; }
  async function sync() {
    const identity = session();
    if (identity !== owner) { invalidate(); owner = identity; due = 0; }
    if (!identity) { invalidate(); return; }
    // Hidden or offline keeps the last sample, as the native apps do; an interrupted read retries on return.
    if (!visible()) { if (pending) { cancel(); due = 0; } return; }
    if (pending || now() < due) return;
    due = now() + 60_000;
    const read = pending = {controller: new AbortController(), timer: null};
    const current = () => pending === read && !read.controller.signal.aborted && session() === identity && visible();
    // Covers the response body as well as headers. A timed-out sample is unknown.
    read.timer = setTimeout(() => { if (pending === read) invalidate(); }, 10_000);
    try {
      const response = await request('/api/v1/server/storage', {cache: 'no-store', signal: read.controller.signal});
      if (!current()) return;
      const sample = response.status === 200 ? storageSample(await response.json()) : null;
      if (current()) display(sample);
    } catch { if (current()) display(null); }
    finally { clearTimeout(read.timer); if (pending === read) pending = null; }
  }
  return {sync, clear};
}

function createServerFooter(sidebar, {preferences, session, online, request}) {
  const footer = sidebar.querySelector('.sidebar-server'), popup = footer.querySelector('.server-popover');
  const info = footer.querySelector('#server-info'), privacy = footer.querySelector('#server-notice');
  const meter = footer.querySelector('#storage-meter'), details = footer.querySelector('#storage-details');
  const summary = details.querySelector('strong'), usage = details.querySelector('small');
  const segments = meter.querySelector('.storage-segments');
  for (let i = 0; i < 9; ++i) segments.append(document.createElement('i'));
  const polling = createStoragePoll({session: () => preferences['storage-enabled'] ? session() : null,
    visible: () => !document.hidden && navigator.onLine !== false && online(), request,
    paint(sample) {
      const used = sample?.used || 0;
      meter.toggleAttribute('data-known', !!sample);
      meter.toggleAttribute('data-no-arc', !used); // A zero-length dash still paints a round cap.
      meter.style.setProperty('--storage-used', used);
      meter.style.setProperty('--storage-signal', sample ? storageColor(used) : 'transparent');
      Array.from(segments.children).forEach((tick, i) => tick.style.setProperty('--storage-part', Math.min(100, Math.max(0, used * 9 - i * 100))));
      summary.textContent = sample ? `${storageSize(sample.available)} free of ${storageSize(sample.total)}` : 'Storage unavailable';
      usage.textContent = sample ? `Server storage · ${Math.round(used)}% used` : 'Server storage';
    },
  });

  const poll = () => polling.sync();
  let compact = false, shared = false, active = null, pinned = false;
  function dismiss() {
    const open = !!active;
    active = null; pinned = false; popup.hidden = details.hidden = privacy.hidden = true;
    return open;
  }
  function open(button) {
    if (button === meter && (meter.hidden || shared)) return;
    if (button !== active) pinned = false;
    active = button;
    privacy.hidden = button !== info; details.hidden = button !== meter && !shared;
    popup.classList.toggle('privacy', !privacy.hidden);
    popup.hidden = false;
  }
  for (const button of [info, meter]) {
    button.addEventListener('pointerenter', e => { if (e.pointerType !== 'touch') open(button); });
    button.addEventListener('pointerleave', e => {
      if (active === button && !pinned && !button.matches(':focus-visible') && !popup.contains(e.relatedTarget)) dismiss();
    });
    button.addEventListener('focus', () => { if (button.matches(':focus-visible')) open(button); });
    button.addEventListener('blur', () => { if (active === button) dismiss(); });
    button.onclick = () => { if (active === button && pinned) dismiss(); else { open(button); pinned = true; } };
  }
  popup.addEventListener('pointerleave', () => { if (!pinned && !active?.matches(':focus-visible')) dismiss(); });
  document.addEventListener('pointerdown', e => { if (!active?.contains(e.target) && !popup.contains(e.target)) dismiss(); });
  document.addEventListener('visibilitychange', () => { if (document.hidden) dismiss(); void poll(); });
  window.addEventListener('online', poll); window.addEventListener('offline', poll);
  function layout(isCompact) {
    compact = isCompact; dismiss();
    const style = preferences['storage-enabled'] ? preferences['storage-style'] : 'off';
    footer.dataset.storageStyle = style;
    meter.hidden = style === 'off';
    // In the compact ring layout the logo and ring are one touch-sized target.
    // Keep both descriptions, not a second control with a tiny annular hit area.
    shared = compact && style === 'ring';
    meter.inert = shared;
    if (shared) details.removeAttribute('role'); else details.setAttribute('role', 'tooltip');
    info.setAttribute('aria-describedby', shared ? 'storage-details server-notice' : 'server-notice');
    footer.querySelector('#server-info-kind').hidden = !shared;
  }
  return {dismiss, layout, poll, clear() { polling.clear(); dismiss(); }, appearance() { layout(compact); void poll(); }};
}
