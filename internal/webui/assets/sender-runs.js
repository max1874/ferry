// Chat timeline only: consecutive messages from one sender form a run. The run's
// first row shows the sender's name and photo outside the bubble. Search,
// Favorites and filter results never call this. Runs are recomputed from the
// list's children, so appends, history pages, recalls and regrouping all agree.
// The local profile photo and name are this device's shared photo and display
// name; the server holds a copy. A run shows the sender's shared name when it
// has one, else the device name; a message's stored sender never changes.
function createSenderRuns(list, {request, message, agentIcon, profile: currentProfile, resolveNode = node => node, suspended = () => false, openProfile}) {
  const photos = new Map(); // `${device}:${revision}` -> {url, failed, waiting: Set<img>}
  let frames = new WeakMap(); // Metadata on every surface, without retaining removed result rows.
  let controller = new AbortController(), generation = 0, viewing = null;
  new MutationObserver(() => refresh()).observe(list, {childList: true});

  function senderOf(node) {
    const original = resolveNode(node);
    const article = original.matches('article.message') ? original : original.matches('.file-batch') ?
      resolveNode(original.querySelector('article.message, [data-timeline-spacer]')) : null;
    const m = article && message(article.dataset.messageId);
    if (!m) return null;
    const device = m.agent === true ? '' : typeof m.sender_id === 'string' && /^[0-9a-f]{32}$/.test(m.sender_id) ? m.sender_id : '';
    const key = m.agent === true ? `agent\n${m.sender_name}` : device ? `device\n${device}` : `name\n${m.sender_name}\n${m.sender_kind}`;
    const seen = device ? currentProfile(device) || profileOf(m) : {photo: '', name: ''};
    return {key, device, photo: /^[0-9a-f]{16}$/.test(seen.photo) ? seen.photo : '', name: seen.name || m.sender_name || 'Unknown device',
      kind: m.sender_kind, agent: m.agent === true};
  }

  function refresh() {
    for (const article of document.querySelectorAll('article.message')) {
      const m = frames.get(article);
      if (m) paintFrame(article, m);
    }
    const used = new Set();
    let previous = null;
    for (const node of list.children) {
      const sender = senderOf(node);
      if (!sender) continue;
      const start = sender.key !== previous;
      previous = sender.key;
      node.classList.add('sender-row');
      node.classList.toggle('run-start', start);
      if (node.hasAttribute('data-timeline-spacer') || suspended(node)) continue;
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
      if (viewing?.key === key) { viewing.viewer?.close(); viewing = null; }
      if (entry.url) URL.revokeObjectURL(entry.url);
      entry.controller?.abort();
      photos.delete(key);
    }
  }
  function build(sender) {
    const mark = document.createElement('div');
    mark.className = 'sender-mark';
    // The label duplicates message metadata; the photo is an independently named action.
    const avatar = document.createElement(sender.photo ? 'button' : 'span');
    if (sender.photo) {
      avatar.type = 'button'; avatar.disabled = true; avatar.setAttribute('aria-hidden', 'true');
      avatar.setAttribute('aria-label', `View profile photo of ${sender.name}`);
      avatar.addEventListener('click', event => {
        event.preventDefault(); event.stopPropagation(); // A batch summary must not toggle.
        const key = `${sender.device}:${sender.photo}`, entry = photos.get(key);
        if (!entry?.url || avatar.disabled) return;
        const viewer = openProfile?.(entry.url, `${sender.name} — profile photo`, avatar);
        if (viewer) viewing = {key, viewer};
      });
    } else avatar.setAttribute('aria-hidden', 'true');
    avatar.className = 'sender-avatar';
    if (sender.agent) { avatar.classList.add('is-agent'); avatar.append(agentIcon()); }
    else {
      const initial = document.createElement('span');
      initial.className = 'sender-initial';
      initial.textContent = Array.from(sender.name.trim())[0]?.toUpperCase() || '?';
      avatar.append(initial);
    }
    const label = document.createElement('span');
    label.className = 'sender-label'; label.setAttribute('aria-hidden', 'true');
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
    image.addEventListener('load', () => { avatar.classList.add('has-photo'); avatar.disabled = false; avatar.removeAttribute('aria-hidden'); }, {once: true});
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

  function profileOf(m) {
    return {photo: typeof m.sender_photo === 'string' ? m.sender_photo : '',
      name: typeof m.sender_display_name === 'string' ? m.sender_display_name.trim() : ''};
  }
  function paintFrame(article, m) {
    if (m.agent === true) return;
    const profile = currentProfile(m.sender_id) || profileOf(m);
    const title = profile.name ? `${profile.name} · ${m.sender_name || 'Unknown device'}` : m.sender_name || 'Unknown device';
    const icon = article.querySelector('.message-source-icon'), label = icon?.querySelector('.sender');
    if (icon && icon.title !== title) icon.title = title;
    if (label && label.textContent !== title) label.textContent = title;
  }
  function frame(article, m) { frames.set(article, m); paintFrame(article, m); }
  // The existing profile settings owner supplies the latest shared profile.
  // This module owns presentation and decoded images only.
  function reset() {
    viewing?.viewer?.close(); viewing = null;
    generation++;
    controller.abort(); controller = new AbortController();
    for (const entry of photos.values()) if (entry.url) URL.revokeObjectURL(entry.url);
    photos.clear(); frames = new WeakMap();
    for (const mark of list.querySelectorAll('.sender-mark')) mark.remove();
  }
  return {reset, refresh, frame};
}
