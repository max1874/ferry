// Same-origin storage isolates servers; validated device IDs isolate connections.
// Only composer text is retained. The local app lock is an interface gate, not encryption.
function createComposerDraft({input, storage = () => localStorage, report = () => {}}) {
  const prefix = 'ferry_composer_draft_v1:', maxBytes = 1024 * 1024;
  const validID = value => typeof value === 'string' && /^[a-f0-9]{32}$/.test(value);
  const validDevice = value => typeof value === 'string' && /^[A-Za-z0-9_-]{1,128}$/.test(value);
  const instance = Array.from(crypto.getRandomValues(new Uint8Array(12)), n => n.toString(16).padStart(2, '0')).join('');
  const bytes = text => new TextEncoder().encode(text).length;
  let key = null, device = null, active = false, revision = 0, value = input.value, stored = null, pending = null, notice = '';
  function warn(text) { if (notice !== text) { notice = text; report(text); } }
  function assign(text) { input.value = value = text; ++revision; }
  function persist() {
    if (!active || !key) return !input.value;
    if (!pending) return true;
    if (pending.text !== undefined && (pending.text.length > maxBytes || bytes(pending.text) > maxBytes)) {
      warn('This text exceeds the 1 MiB local draft limit. Shorten or copy it before leaving; it has not been saved in this browser.');
      return false;
    }
    try {
      const target = storage();
      if (pending.text !== undefined) {
        pending.raw ||= JSON.stringify({version:1, text:pending.text, revision:pending.revision});
        target.setItem(key, pending.raw); stored = pending.raw;
      } else {
        // A confirmed send owns only its captured record, not another tab's newer draft.
        const latest = target.getItem(key);
        if (!pending.compare || latest === pending.expected) { target.removeItem(key); stored = null; }
        else stored = latest;
      }
      pending = null; warn(''); return true;
    } catch {
      warn(pending.text !== undefined ?
        'Draft could not be saved in this browser. Keep this tab open or copy the text before leaving.' :
        'Could not clear the saved draft in this browser. It may reappear when Ferry is reopened.');
      return false;
    }
  }
  function edited() {
    if (!active || !key) return false;
    value = input.value; ++revision;
    pending = value ? {text:value, revision:instance + ':' + revision} : {};
    return persist();
  }
  function flush() {
    if (active && input.value !== value) return edited();
    return persist();
  }
  function open(deviceID, timelineID) {
    if (!validDevice(deviceID) || !(timelineID === 'default' || validID(timelineID))) {
      active = false; key = device = pending = stored = null; assign('');
      warn('The device or timeline identity is unavailable. Text drafts cannot be saved in this browser.');
      return;
    }
    const next = prefix + deviceID + ':' + timelineID;
    // Unlock/reconnect of the same document keeps newer in-memory typing intact.
    if (key === next) { active = true; flush(); return; }
    key = next; device = deviceID; active = true; pending = stored = null; assign('');
    try {
      const raw = storage().getItem(key);
      if (raw !== null) {
        if (raw.length > maxBytes * 6 + 256) throw new Error('Invalid draft size');
        const saved = JSON.parse(raw);
        if (saved?.version !== 1 || typeof saved.text !== 'string' || saved.text.length > maxBytes || bytes(saved.text) > maxBytes ||
            typeof saved.revision !== 'string' || saved.revision.length > 100) throw new Error('Invalid draft');
        assign(saved.text); stored = raw;
      }
      warn('');
    } catch {
      warn('The saved text draft could not be read from this browser. It has not been removed.');
    }
  }
  function pause() { flush(); active = false; }
  function detach(save = true) { if (save) pause(); else active = false; key = device = pending = stored = null; }
  function capture() { flush(); return {key, revision, text:input.value, stored}; }
  function confirmed(snapshot) {
    if (!active || !snapshot || key !== snapshot.key || revision !== snapshot.revision || input.value !== snapshot.text) return false;
    assign('');
    pending = {compare:true, expected:snapshot.stored};
    persist();
    return true;
  }
  function retire() {
    const retired = device;
    active = false; key = device = pending = stored = null; assign('');
    if (!validDevice(retired)) return true;
    try {
      const target = storage(), namespace = prefix + retired + ':', keys = [];
      for (let i = 0; i < target.length; i++) { const candidate = target.key(i); if (candidate?.startsWith(namespace)) keys.push(candidate); }
      for (const candidate of keys) target.removeItem(candidate);
      warn(''); return true;
    } catch {
      warn('Could not remove this connection’s saved drafts. Clear Ferry’s site data to remove them from this browser.');
      return false;
    }
  }
  return {open, edited, flush, pause, detach, capture, confirmed, retire,
    get unsaved() { return !!pending || active && input.value !== value; }};
}
