// Chat timeline only: consecutive messages from one sender form a run. The run's
// first row shows the sender's name and photo outside the bubble. Search,
// Favorites and filter results never call this. Runs are recomputed from the
// list's children, so appends, history pages, recalls and regrouping all agree.
// The local profile photo is this device's shared photo; the server holds a copy.
function createSenderRuns(list, {request, message, agentIcon, ownDevice, localPhoto, notice}) {
  const photos = new Map(); // `${device}:${revision}` -> {url, failed, waiting: Set<img>}
  const latest = new Map(); // device id -> newest revision seen on a read ('' = none)
  let controller = new AbortController(), generation = 0, sharing = Promise.resolve(), refreshQueued = false;
  new MutationObserver(() => refresh()).observe(list, {childList: true});

  function senderOf(node) {
    const article = node.matches('article.message') ? node : node.matches('.file-batch') ? node.querySelector('article.message') : null;
    const m = article && message(article.dataset.messageId);
    if (!m) return null;
    const device = m.agent === true ? '' : typeof m.sender_id === 'string' && /^[0-9a-f]{32}$/.test(m.sender_id) ? m.sender_id : '';
    const key = m.agent === true ? `agent\n${m.sender_name}` : device ? `device\n${device}` : `name\n${m.sender_name}\n${m.sender_kind}`;
    const photo = device ? (latest.has(device) ? latest.get(device) : m.sender_photo || '') : '';
    return {key, device, photo: /^[0-9a-f]{16}$/.test(photo) ? photo : '', name: m.sender_name || 'Unknown device', kind: m.sender_kind,
      agent: m.agent === true};
  }

  function refresh() {
    refreshQueued = false;
    const used = new Set();
    let previous = null;
    for (const node of list.children) {
      const sender = senderOf(node);
      if (!sender) continue;
      const start = sender.key !== previous;
      previous = sender.key;
      node.classList.add('sender-row');
      node.classList.toggle('run-start', start);
      const host = node.matches('.file-batch') ? node.querySelector(':scope > summary') : node;
      let mark = host.querySelector(':scope > .sender-mark');
      const signature = `${sender.key}\n${sender.photo}\n${sender.name}`;
      if (!start) { mark?.remove(); continue; }
      if (sender.photo) used.add(`${sender.device}:${sender.photo}`);
      if (mark?.dataset.signature === signature) continue;
      mark?.remove();
      mark = build(sender);
      mark.dataset.signature = signature;
      host.prepend(mark);
    }
    // Release photos no run start shows any more (older revisions, recalled rows, switched timeline).
    for (const [key, entry] of photos) {
      if (used.has(key)) continue;
      if (entry.url) URL.revokeObjectURL(entry.url);
      entry.controller?.abort();
      photos.delete(key);
    }
  }
  function queueRefresh() {
    if (refreshQueued) return;
    refreshQueued = true;
    queueMicrotask(refresh);
  }

  function build(sender) {
    const mark = document.createElement('div');
    mark.className = 'sender-mark';
    mark.setAttribute('aria-hidden', 'true'); // The metadata line already names the sender for assistive technology.
    const avatar = document.createElement('span');
    avatar.className = 'sender-avatar';
    if (sender.agent) { avatar.classList.add('is-agent'); avatar.append(agentIcon()); }
    else {
      const initial = document.createElement('span');
      initial.className = 'sender-initial';
      initial.textContent = Array.from(sender.name.trim())[0]?.toUpperCase() || '?';
      avatar.append(initial);
    }
    const label = document.createElement('span');
    label.className = 'sender-label';
    label.textContent = sender.name;
    mark.append(avatar, label);
    if (sender.photo) show(avatar, sender.device, sender.photo);
    return mark;
  }

  // The fallback stays visible until the photo decodes; a failure leaves it, never a spinner.
  function show(avatar, device, revision) {
    const key = `${device}:${revision}`;
    let entry = photos.get(key);
    if (entry?.failed) return;
    const image = document.createElement('img');
    image.alt = '';
    image.addEventListener('load', () => avatar.classList.add('has-photo'), {once: true});
    image.addEventListener('error', () => image.remove(), {once: true});
    avatar.append(image);
    if (entry?.url) { image.src = entry.url; return; }
    if (entry) { entry.waiting.add(image); return; }
    entry = {url: '', failed: false, waiting: new Set([image]), controller: new AbortController()};
    photos.set(key, entry);
    void fetchPhoto(key, device, entry, generation);
  }
  async function fetchPhoto(key, device, entry, started) {
    const signal = AbortSignal.any([controller.signal, entry.controller.signal]);
    try {
      const response = await request(`/api/v1/devices/${device}/photo`, {signal});
      if (!response.ok || !/^image\/(jpeg|png|webp)$/.test(response.headers.get('Content-Type') || '')) {
        await response.body?.cancel();
        throw new Error(`Photo request failed (${response.status}).`);
      }
      const blob = await response.blob();
      if (started !== generation || photos.get(key) !== entry) return;
      entry.url = URL.createObjectURL(blob);
      for (const image of entry.waiting) if (image.isConnected) image.src = entry.url;
    } catch {
      if (started !== generation || photos.get(key) !== entry) return;
      entry.failed = true; // Revoked, removed or unreachable: the fallback stays.
      for (const image of entry.waiting) image.remove();
    } finally { entry.waiting.clear(); }
  }

  // Every read returns the sender's current revision, so the newest one read wins.
  function note(m) {
    if (!m || m.agent === true || typeof m.sender_id !== 'string') return;
    const revision = typeof m.sender_photo === 'string' ? m.sender_photo : '';
    if (latest.get(m.sender_id) === revision) return;
    latest.set(m.sender_id, revision);
    queueRefresh();
  }

  function setOwn(device, revision) {
    if (latest.get(device.id) === revision) return;
    latest.set(device.id, revision);
    queueRefresh();
  }
  function localBytes() {
    const value = localPhoto(), prefix = 'data:image/png;base64,';
    if (!value?.startsWith(prefix)) return null;
    return Uint8Array.from(atob(value.slice(prefix.length)), c => c.charCodeAt(0));
  }
  // Make the server copy match this browser's local photo. Calls run one at a
  // time and each reads the local photo when it starts, so the last save wins.
  function share() {
    const started = generation, signal = controller.signal;
    const run = async () => {
      const device = ownDevice();
      if (started !== generation || !device) return;
      const local = localBytes();
      const path = `/api/v1/devices/${device.id}/photo`;
      const current = await request(path, {cache: 'no-store', signal});
      let same = false;
      if (current.ok) {
        const remote = new Uint8Array(await current.arrayBuffer());
        same = !!local && remote.length === local.length && remote.every((byte, i) => byte === local[i]);
      } else {
        await current.body?.cancel();
        if (current.status !== 404) throw new Error(`Request failed (${current.status}).`);
        same = !local;
      }
      if (started !== generation) return;
      if (same) {
        setOwn(device, (current.ok && current.headers.get('ETag')?.replaceAll('"', '')) || '');
        return;
      }
      const response = local ?
        await request(path, {method: 'PUT', body: local, headers: {'Content-Type': 'image/png'}, signal}) :
        await request(path, {method: 'DELETE', signal});
      if (!response.ok) {
        const body = await response.json().catch(() => null);
        throw new Error(body?.error?.message || `Request failed (${response.status}).`);
      }
      const revision = local ? (await response.json()).photo : '';
      if (started === generation) setOwn(device, revision);
    };
    sharing = sharing.then(run).catch(error => {
      if (started === generation && !signal.aborted && error.name !== 'AbortError') {
        notice(`Saved in this browser, but the photo was not updated on the server: ${error.message}`);
      }
    });
    return sharing;
  }

  // Lock, disconnect, a new session or another timeline: drop every request and object URL.
  function reset() {
    generation++;
    controller.abort();
    controller = new AbortController();
    for (const entry of photos.values()) if (entry.url) URL.revokeObjectURL(entry.url);
    photos.clear();
    latest.clear();
    sharing = Promise.resolve();
    for (const mark of list.querySelectorAll('.sender-mark')) mark.remove();
  }

  return {note, share, reset, refresh};
}
