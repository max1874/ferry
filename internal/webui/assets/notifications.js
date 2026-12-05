// Browser notifications while a Ferry tab is open: the Notification API only,
// no push service or cloud. The preferences belong to this browser like the
// display preferences. Cursors stay in memory for one session; no message text
// is stored. The open timeline uses the chat's own feed; other enabled
// timelines get a small forward-only read every 15 seconds.
function createNotifications({session, room, rooms, managed, request, lostSession, open, menuVisible = () => true, menuChanged = () => {}}) {
  const $ = id => document.getElementById(id);
  const prefix = 'ferry.web.v1.', askedKey = prefix + 'notify-turn-asked';
  const defaults = {'notify-agent-replies': true, 'notify-new-messages': false, 'notify-timelines': 'all',
    'notify-selected': [], 'notify-muted': [], 'notify-for': 'all', 'notify-preview': false};
  const choices = {'notify-timelines': ['all', 'selected'], 'notify-for': ['all', 'files']};
  const values = {...defaults};
  const CADENCE = 15000, PAGE = 50, PAGES = 4, FRESH = 5000, EXCERPT = 100;
  const roomID = /^(?:default|[a-f0-9]{32})$/, integer = n => Number.isSafeInteger(n) && n >= 0;
  const section = $('notification-settings'), status = $('notify-status'), list = $('notify-timeline-list');
  const agent = $('notify-agent-replies'), messages = $('notify-new-messages'), scope = $('notify-timelines');
  const kind = $('notify-for'), preview = $('notify-preview'), mute = $('mute-timeline');
  const boxes = new Map(); // Timeline ID → its checkbox in the Selected timelines checklist.
  const notes = new Map(); // Tag → the shown notification; the same tag replaces a burst.
  let state = null, pendingOpen = null, lastManaged = '', failed = false, asked = false;

  const supported = () => window.isSecureContext === true && typeof window.Notification === 'function';
  const granted = () => supported() && Notification.permission === 'granted';
  const anyOn = () => values['notify-agent-replies'] || values['notify-new-messages'];
  const foreground = () => !document.hidden && document.hasFocus();
  // An unreadable lock record counts as set: never reveal a preview on a doubt.
  const lockSet = () => { try { return FerryLocalLock.enabled(); } catch { return true; } };
  const notice = text => { $('preferences-status').textContent = text; };
  const tagFor = id => `ferry-timeline-${id}`;

  function valid(key, value) {
    if (typeof defaults[key] === 'boolean') return typeof value === 'boolean';
    if (key === 'notify-selected' || key === 'notify-muted') return Array.isArray(value) && value.length <= 256 &&
      value.every(id => typeof id === 'string' && roomID.test(id)) && new Set(value).size === value.length;
    return choices[key].includes(value);
  }
  function load(key) {
    let value = defaults[key];
    try {
      const raw = localStorage.getItem(prefix + key);
      if (raw !== null) {
        const saved = JSON.parse(raw);
        if (!valid(key, saved)) throw new Error();
        value = saved;
      }
    } catch { notice('Some local settings could not be read.'); }
    values[key] = value;
  }
  function save(key, value) {
    try {
      if (!valid(key, value)) throw new Error();
      if (JSON.stringify(value) === JSON.stringify(defaults[key])) localStorage.removeItem(prefix + key);
      else localStorage.setItem(prefix + key, JSON.stringify(value));
      values[key] = value;
      notice('Saved in this browser.');
      return true;
    } catch { notice('This setting could not be saved in this browser.'); return false; }
    finally { changed(); }
  }
  function reload() { Object.keys(defaults).forEach(load); changed(); }

  // Without timeline support the server has Default only.
  function catalog() {
    const listed = rooms();
    return listed.length ? listed : [{id: 'default', name: 'Default'}];
  }
  // The descriptor owns the managed ID. It is not read while hidden or on an
  // ordinary timeline; then use the last known ID or the catalog's marker.
  function managedID(listed) {
    const known = managed();
    if (known) lastManaged = known;
    const id = known || lastManaged || listed.find(r => r.protected === true)?.id || '';
    return listed.some(r => r.id === id) ? id : ''; // A disabled managed timeline is not listed.
  }
  function watched() {
    const listed = catalog(), agentRoom = values['notify-agent-replies'] ? managedID(listed) : '';
    const all = values['notify-timelines'] === 'all', picked = values['notify-selected'], out = new Map();
    for (const r of listed) {
      if (values['notify-muted'].includes(r.id)) continue;
      const agentReplies = r.id === agentRoom;
      const newMessages = values['notify-new-messages'] && (all || picked.includes(r.id));
      if (agentReplies || newMessages) out.set(r.id, {agentReplies, newMessages});
    }
    return out;
  }
  // The open timeline is read by the chat feed, never twice.
  const others = s => [...watched().keys()].filter(id => id !== room() && !s.missing.has(id));

  function syncMenu() {
    if (!mute) return;
    mute.hidden = !values['notify-new-messages'] || !session() || !menuVisible();
    const enabled = watched().has(room());
    const label = enabled ? 'Mute timeline' : 'Unmute timeline';
    mute.querySelector('span').textContent = label;
    mute.setAttribute('aria-label', label);
    mute.querySelector('path').setAttribute('d', enabled
      ? 'M3 3l18 18M9 5a6 6 0 0 1 9 5v4l2 3H9M6 9v5l-2 3h1M10 21h4'
      : 'M18 8a6 6 0 0 0-12 0v6l-2 3h16l-2-3zM10 21h4');
    menuChanged();
  }
  if (mute) mute.onclick = () => {
    if (mute.hidden || !session()) return;
    const id = room(), silenced = values['notify-muted'];
    const selected = values['notify-selected'];
    const enabled = watched().has(id);
    if (enabled) save('notify-muted', [...silenced, id]);
    else {
      if (values['notify-timelines'] === 'selected' && !selected.includes(id) && !save('notify-selected', [...selected, id])) return;
      if (save('notify-muted', silenced.filter(other => other !== id))) ask();
    }
  };

  function renderList() {
    const listed = catalog(), ok = supported();
    for (const [id, box] of boxes) if (!listed.some(r => r.id === id)) { box.parentElement.remove(); boxes.delete(id); }
    listed.forEach((r, i) => {
      let box = boxes.get(r.id);
      if (!box) {
        const label = document.createElement('label');
        box = document.createElement('input'); box.type = 'checkbox'; box.value = r.id;
        label.append(box, document.createElement('span'));
        boxes.set(r.id, box);
      }
      const label = box.parentElement;
      if (label.lastChild.textContent !== r.name) label.lastChild.textContent = r.name;
      if (list.children[i] !== label) list.insertBefore(label, list.children[i] || null);
      box.checked = values['notify-selected'].includes(r.id);
      box.disabled = !ok;
    });
  }
  function render() {
    const ok = supported();
    for (const control of section.querySelectorAll('input, select')) control.disabled = !ok;
    scope.disabled = kind.disabled = !ok || !values['notify-new-messages']; // Like other dependent settings.
    agent.checked = values['notify-agent-replies'];
    messages.checked = values['notify-new-messages'];
    preview.checked = values['notify-preview'];
    if (scope.value !== values['notify-timelines']) scope.value = values['notify-timelines'];
    if (kind.value !== values['notify-for']) kind.value = values['notify-for'];
    list.hidden = !values['notify-new-messages'] || values['notify-timelines'] !== 'selected';
    renderList();
    syncMenu();
    $('notify-lock-note').hidden = !lockSet();
    const text = !ok ? 'Browser notifications need HTTPS or localhost.' : !anyOn() ? '' :
      Notification.permission === 'denied' ? 'Notifications are blocked. Allow them in browser settings.' :
      failed ? 'This browser didn’t show the notification.' : '';
    if (status.textContent !== text) status.textContent = text;
  }
  function changed() {
    render();
    for (const [tag, note] of notes) if (!watched().has(tag.slice('ferry-timeline-'.length))) { note.close(); notes.delete(tag); }
    if (state) { state.last = -Infinity; prune(state); } // Seed newly enabled timelines on the next poll.
  }

  // Ask only inside an explicit user action, and only while the browser hasn't decided.
  function ask() {
    if (!supported() || Notification.permission !== 'default') return;
    let answer;
    try { answer = Notification.requestPermission(); } catch { render(); return; }
    Promise.resolve(answer).then(changed, changed);
  }
  for (const [box, key] of [[agent, 'notify-agent-replies'], [messages, 'notify-new-messages'], [preview, 'notify-preview']]) {
    box.addEventListener('change', () => {
      if (!supported()) { render(); return; }
      if (save(key, box.checked) && box.checked && key !== 'notify-preview') ask();
    });
  }
  scope.addEventListener('change', () => save('notify-timelines', scope.value));
  kind.addEventListener('change', () => save('notify-for', kind.value));
  list.addEventListener('change', event => {
    const box = event.target;
    if (!(box instanceof HTMLInputElement) || boxes.get(box.value) !== box) return;
    const rest = values['notify-selected'].filter(id => id !== box.value);
    save('notify-selected', box.checked ? [...rest, box.value] : rest);
  });
  window.addEventListener('storage', event => {
    if (event.storageArea !== localStorage) return;
    if (event.key === null || event.key.startsWith(prefix) && Object.hasOwn(defaults, event.key.slice(prefix.length))) reload();
  });

  // Another focused Ferry tab may be showing a timeline. Each tab repeats what
  // it is viewing while it is; a silent or closed tab stops counting.
  const tab = Array.from(crypto.getRandomValues(new Uint8Array(8)), b => b.toString(16).padStart(2, '0')).join('');
  const channel = typeof BroadcastChannel === 'function' ? new BroadcastChannel('ferry.notifications.v1') : null;
  const viewers = new Map(); // Other tab → {room, at}
  let announced = '', announcedAt = 0;
  if (channel) channel.onmessage = ({data}) => {
    if (typeof data?.tab !== 'string' || data.tab === tab || typeof data.room !== 'string') return;
    if (data.room) viewers.set(data.tab, {room: data.room, at: performance.now()});
    else viewers.delete(data.tab);
  };
  function announce() {
    const now = performance.now(), viewing = state && foreground() ? room() : '';
    if (!channel || viewing === announced && (!viewing || now - announcedAt < 1000)) return;
    announced = viewing; announcedAt = now;
    channel.postMessage({tab, room: viewing});
  }
  function viewedElsewhere(id) {
    const now = performance.now();
    for (const [other, v] of viewers) if (now - v.at >= FRESH) viewers.delete(other); // Gone without a goodbye.
    return [...viewers.values()].some(v => v.room === id);
  }

  function ensure() {
    const owner = session();
    if (!owner || owner.aborted) { if (state) reset(); return null; }
    if (state && state.owner !== owner) reset();
    return state ||= {owner, cursors: new Map(), missing: new Set(), last: -Infinity, controller: null};
  }
  function prune(s) {
    const keep = granted() && anyOn() ? new Set(others(s)) : new Set();
    for (const id of s.cursors.keys()) if (!keep.has(id)) s.cursors.delete(id); // Re-enabling seeds again: no backlog.
  }
  function reset() {
    state?.controller?.abort();
    state = pendingOpen = null; lastManaged = '';
    for (const note of notes.values()) note.close();
    notes.clear();
    announce();
  }

  function qualifies(m, want) {
    // Only another device's live text or file. Edits, recalls and stars never reach here.
    if (!m || typeof m.id !== 'string' || m.is_current_device !== false || (m.kind !== 'text' && m.kind !== 'file')) return false;
    if (m.agent === true) return want.agentReplies;
    return want.newMessages && (values['notify-for'] !== 'files' || m.kind === 'file');
  }
  function excerpt(m) {
    if (m.kind === 'file') return typeof m.file?.name === 'string' ? m.file.name : '';
    const chars = Array.from(typeof m.text === 'string' ? m.text.replace(/\s+/g, ' ').trim() : '');
    return chars.length > EXCERPT ? chars.slice(0, EXCERPT).join('') + '…' : chars.join('');
  }
  function show(s, id, m) {
    if (state !== s || !granted() || !watched().has(id) || viewedElsewhere(id)) return;
    const name = catalog().find(r => r.id === id)?.name || 'Ferry';
    const detail = values['notify-preview'] && !lockSet(), sender = typeof m.sender_name === 'string' && m.sender_name.trim();
    const title = detail ? `${sender || 'Ferry'} · ${name}` : m.agent === true ? 'The Agent replied' : `New message in ${name}`;
    const tag = tagFor(id);
    let note;
    // Some browsers (Chrome on Android) allow only service-worker notifications.
    try { note = new Notification(title, {tag, body: detail ? excerpt(m) : '', icon: '/ferry-icon-256.png'}); }
    catch { failed = true; render(); return; }
    if (failed) { failed = false; render(); }
    notes.set(tag, note);
    const forget = () => { if (notes.get(tag) === note) notes.delete(tag); };
    note.addEventListener('close', forget);
    note.addEventListener('click', () => {
      note.close(); forget();
      if (state !== s || session() !== s.owner) return;
      window.focus();
      pendingOpen = {s, id};
      resume();
    });
  }
  // The switch reviews unsent work, which needs a visible page. Focus arrives later.
  function resume() {
    const p = pendingOpen;
    if (!p || document.hidden) return;
    pendingOpen = null;
    if (state === p.s && session() === p.s.owner) open(p.id);
  }
  function viewed() {
    if (!state || !foreground()) return;
    const tag = tagFor(room());
    notes.get(tag)?.close(); notes.delete(tag);
  }
  document.addEventListener('visibilitychange', () => { resume(); viewed(); announce(); });
  window.addEventListener('focus', () => { viewed(); announce(); });
  window.addEventListener('blur', announce);
  window.addEventListener('pagehide', () => { announced = ''; channel?.postMessage({tab, room: ''}); });

  function read(s, id, path, signal) {
    return FerryExport.bounded(signal, async pending => {
      const response = await request(path, {cache: 'no-store', signal: pending});
      pending.throwIfAborted();
      if (response.status === 401) {
        if (state === s && session() === s.owner) lostSession();
        throw new DOMException('This device is no longer connected.', 'AbortError');
      }
      if (!response.ok) {
        const error = await responseError(response);
        pending.throwIfAborted();
        // Skip a removed timeline until the catalog changes; never redirect to another.
        if (response.status === 404 && error.code === 'timeline_not_found' && state === s) { s.missing.add(id); s.cursors.delete(id); }
        throw error;
      }
      const data = await response.json();
      pending.throwIfAborted();
      return data;
    });
  }
  async function check(s, id, signal) {
    const base = `/api/v1/timelines/${id}/messages`;
    let cursor = s.cursors.get(id);
    if (!cursor) {
      // First sight: start after the newest message. History is never announced.
      const page = await read(s, id, `${base}?history=timeline&limit=1`, signal);
      if (!integer(page?.next_cursor) || !integer(page.next_retraction_cursor)) throw new Error('Invalid timeline history watermarks.');
      if (state === s && !s.cursors.has(id) && others(s).includes(id)) s.cursors.set(id, {after: page.next_cursor, recall: page.next_retraction_cursor});
      return;
    }
    let latest = null;
    for (let i = 0; i < PAGES; i++) {
      const page = await read(s, id, `${base}?after=${cursor.after}&after_retraction=${cursor.recall}&live_only=1&limit=${PAGE}`, signal);
      if (!Array.isArray(page?.messages) || page.messages.length > PAGE || !integer(page.next_cursor) || page.next_cursor < cursor.after ||
          !Array.isArray(page.retracted_ids) || !integer(page.next_retraction_cursor) || page.next_retraction_cursor < cursor.recall) {
        throw new Error('Invalid timeline feed page.');
      }
      const want = watched().get(id);
      if (state !== s || s.cursors.get(id) !== cursor || !want) return; // Pruned, reset or turned off meanwhile.
      const recalled = new Set(page.retracted_ids);
      if (latest && recalled.has(latest.id)) latest = null;
      for (const m of page.messages) if (!recalled.has(m?.id) && qualifies(m, want)) latest = m;
      const more = page.messages.length === PAGE && page.next_cursor > cursor.after;
      cursor = {after: page.next_cursor, recall: page.next_retraction_cursor};
      s.cursors.set(id, cursor);
      if (!more) break;
    }
    if (latest) show(s, id, latest);
  }
  async function round(s) {
    const controller = s.controller = new AbortController(), abort = () => controller.abort();
    s.owner.addEventListener('abort', abort, {once: true});
    try {
      for (const id of others(s)) {
        if (state !== s || controller.signal.aborted) return;
        // A failed read keeps its cursor; the next round reads the same range again.
        try { await check(s, id, controller.signal); } catch (error) { if (error.name === 'AbortError') return; }
      }
    } finally {
      s.owner.removeEventListener('abort', abort);
      if (s.controller === controller) s.controller = null;
    }
  }

  Object.keys(defaults).forEach(load);
  render();
  return {
    // Called by the app's poll timer: refresh the section, then read due timelines.
    tick() {
      render();
      const s = ensure();
      announce();
      if (!s) return;
      prune(s);
      if (!granted() || !anyOn() || s.controller || performance.now() - s.last < CADENCE) return;
      s.last = performance.now();
      void round(s);
    },
    // A hidden tab keeps reading the open feed only for an enabled notification.
    get followsOpen() { return !!ensure() && granted() && watched().has(room()); },
    // New rows from the open timeline's live feed (never its opening history).
    openFeed(rows) {
      const s = ensure(), want = s && granted() && !foreground() && watched().get(room());
      if (!want) return;
      let latest = null;
      for (const m of rows) if (qualifies(m, want)) latest = m;
      if (latest) show(s, room(), latest);
    },
    // Inside an explicit Agent turn: the first one may ask for permission, once.
    agentTurn(cap) {
      if (asked || !values['notify-agent-replies'] || !cap?.can_operate || !cap.online || !supported() || Notification.permission !== 'default') return;
      try {
        if (localStorage.getItem(askedKey) === 'true') return; // Another tab already asked.
        localStorage.setItem(askedKey, 'true');
      } catch { /* Without storage, still ask only once in this tab. */ }
      asked = true; ask();
    },
    syncMenu,
    catalogChanged() { if (state) state.missing.clear(); changed(); },
    reset,
  };
}
