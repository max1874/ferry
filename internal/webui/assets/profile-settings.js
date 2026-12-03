// The browser owns its profile; the server holds a copy for the other devices.
// A fresh installation reads an existing server profile without replacing it.
function createProfileSettings({form, request, session, device, active, capable, lostSession, readError, changed, writeSignal, invalidateCrop = () => {}}) {
  const name = form.querySelector('#profile-name'), preview = form.querySelector('#profile-preview');
  const choose = form.querySelector('#choose-profile-photo'), remove = form.querySelector('#remove-profile-photo');
  const retry = form.querySelector('#retry-profile'), status = form.querySelector('#profile-status');
  const sidebarName = document.querySelector('#sidebar-name'), sidebarPhoto = document.querySelector('#sidebar-photo');
  const profileButton = document.querySelector('#profile-button'), expand = document.querySelector('#expand-profile-photo');
  const keys = {name: 'ferry.web.v1.profile-name', photo: 'ferry.web.v1.profile-photo'};
  const local = {name: '', photo: ''}, known = {name: false, photo: false}, versions = {name: 0, photo: 0};
  const images = new Map(), iconVersions = new WeakMap();
  const pngPrefix = 'data:image/png;base64,';
  let pickSerial = 0;
  let generation = 0, connected = null, ready = false, sharing = Promise.resolve(), queued = null, pending = null;
  let sharingError = false, fallbackPhoto = '', failedPhoto = '';
  const path = id => `/api/v1/devices/${id}`;
  const current = context => ready && context.generation === generation && context.session !== null && context.session === session();
  const readable = (context, signal) => current(context) && !signal.aborted;
  const shownPhoto = () => known.photo ? local.photo : fallbackPhoto;
  function valid(part, value) {
    if (typeof value !== 'string') return false;
    if (part === 'name') return value.length <= 64;
    if (!value) return true;
    if (value.length > 128 * 1024 || !value.startsWith(pngPrefix) || !/^[A-Za-z0-9+/]+=*$/.test(value.slice(pngPrefix.length))) return false;
    const head = Uint8Array.from(atob(value.slice(pngPrefix.length, pngPrefix.length + 32)), c => c.charCodeAt(0));
    const dimensions = rasterHeader(head);
    return dimensions?.type === 'image/png' && dimensions.width === 128 && dimensions.height === 128;
  }
  function render() {
    const focused = document.activeElement;
    name.disabled = choose.disabled = !ready;
    remove.disabled = !ready || !shownPhoto();
    retry.hidden = !sharingError;
    retry.disabled = !!pending || !!queued;
    // Remove and Retry disable themselves when pressed; keep keyboard focus in the profile.
    if ((focused === remove || focused === retry) && (focused.disabled || focused.hidden)) {
      if (!choose.disabled) choose.focus();
    }
    const photo = shownPhoto();
    expand.disabled = !ready || !photo || failedPhoto === photo || !preview.complete || !preview.naturalWidth || preview.getAttribute('src') !== photo;
  }
  function paint() {
    if (name.value !== local.name) name.value = local.name;
    const label = local.name.trim() || 'Ferry', photo = shownPhoto();
    sidebarName.textContent = label;
    profileButton.title = `${label} — Open local profile settings`;
    const viewer = document.querySelector('.profile-viewer');
    if (viewer && viewer.querySelector('img').getAttribute('src') !== photo) viewer.click();
    const display = failedPhoto === photo ? '' : photo;
    if (sidebarPhoto.getAttribute('src') !== (display || '/ferry-icon-64.png')) sidebarPhoto.src = display || '/ferry-icon-64.png';
    if (preview.getAttribute('src') !== (display || '/ferry-icon-256.png')) preview.src = display || '/ferry-icon-256.png';
    preview.alt = photo ? 'Local profile photo' : 'Default Ferry icon';
    render();
  }
  function readLocal(parts = ['name', 'photo'], external = false) {
    const loaded = [];
    for (const part of parts) {
      try {
        const raw = localStorage.getItem(keys[part]), value = raw === null ? '' : JSON.parse(raw);
        if (!valid(part, value)) throw new Error();
        local[part] = value; known[part] = raw !== null || external; versions[part]++; loaded.push(part);
      } catch { status.textContent = 'Some local profile settings could not be read.'; }
    }
    paint();
    return loaded;
  }
  function saveLocal(part, value) {
    if (!ready || !active()) return false;
    try {
      if (!valid(part, value)) throw new Error();
      // An explicit empty value records removal; an absent key is a fresh browser.
      localStorage.setItem(keys[part], JSON.stringify(value));
      if (known[part] && local[part] === value) return true;
      local[part] = value; known[part] = true; versions[part]++;
      if (part === 'photo') failedPhoto = '';
      paint();
      status.textContent = 'Saved in this browser.';
      void share([part]);
      return true;
    } catch { paint(); status.textContent = 'This profile change could not be saved in this browser.'; return false; }
  }
  async function photoURL(id, revision) {
    if (!/^[a-f0-9]{32}$/.test(id) || !/^[a-f0-9]{16}$/.test(revision)) return '';
    const key = `${id}:${revision}`;
    if (images.has(key)) return images.get(key).promise;
    const context = session(), abort = new AbortController();
    const timeout = setTimeout(() => abort.abort(), 15000);
    const entry = {abort, url: '', promise: null};
    entry.promise = (async () => {
      try {
        const response = await request(`${path(id)}/photo`, {cache: 'no-store', signal: abort.signal});
        const type = response.headers.get('Content-Type')?.split(';')[0].trim();
        if (!response.ok || !['image/png', 'image/jpeg', 'image/webp'].includes(type)) {
          await response.body?.cancel(); return '';
        }
        const blob = await boundedPreviewBlob(response, 256 * 1024);
        if (abort.signal.aborted || context !== session()) return '';
        entry.url = URL.createObjectURL(blob);
        return entry.url;
      } catch { return ''; }
      finally { clearTimeout(timeout); if (!entry.url && images.get(key) === entry) images.delete(key); }
    })();
    images.set(key, entry);
    return entry.promise;
  }
  function decorate(message, icon, label) {
    const revision = {}; iconVersions.set(icon, revision);
    // The connection name stays beside a chosen one, so no device can pass for another.
    label.textContent = message.sender_display_name ? `${message.sender_display_name} · ${message.sender_name}` : message.sender_name;
    if (!message.sender_photo || !message.sender_id) return;
    const context = session();
    void photoURL(message.sender_id, message.sender_photo).then(url => {
      if (!url || context !== session() || !icon.isConnected || iconVersions.get(icon) !== revision) return;
      const image = document.createElement('img');
      image.className = 'sender-photo'; image.alt = '';
      image.addEventListener('load', () => {
        if (context === session() && icon.isConnected && iconVersions.get(icon) === revision) icon.replaceChildren(image);
      }, {once: true});
      image.src = url;
    });
  }
  async function requireOK(response) {
    if (response.status === 401) lostSession();
    if (!response.ok) throw new Error(await readError(response));
  }
  async function shareName(context, signal) {
    const revision = versions.name;
    const response = await request('/api/v1/devices', {cache: 'no-store', signal});
    if (!readable(context, signal)) return;
    await requireOK(response);
    const payload = await response.json();
    if (!readable(context, signal) || revision !== versions.name) return;
    const own = payload.devices?.find(value => value.id === context.id);
    if (!own) throw new Error('This device is not in the current session.');
    const remote = own.display_name || '';
    if (typeof remote !== 'string') throw new Error('The current profile name could not be read.');
    if (!known.name) { local.name = remote; paint(); changed({display_name: remote}); return; }
    const value = local.name.trim();
    if (new TextEncoder().encode(value).length > 64) throw new Error('Use at most 64 UTF-8 bytes for the shared name.');
    if (value !== remote) {
      const result = await request(`${path(context.id)}/name`, value ? {
        method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({name: value}), signal,
      } : {method: 'DELETE', signal});
      if (!readable(context, signal)) return;
      await requireOK(result);
      await result.body?.cancel();
    }
    if (readable(context, signal) && revision === versions.name) changed({display_name: value});
  }
  async function sharePhoto(context, signal) {
    const revision = versions.photo;
    const response = await request(`${path(context.id)}/photo`, {cache: 'no-store', signal});
    if (!readable(context, signal)) return;
    let remote = null, blob = null, confirmed = '';
    if (response.ok) {
      const type = response.headers.get('Content-Type')?.split(';')[0].trim();
      if (!['image/png', 'image/jpeg', 'image/webp'].includes(type)) throw new Error('The current profile photo could not be read.');
      blob = await boundedPreviewBlob(response, 256 * 1024);
      remote = new Uint8Array(await blob.arrayBuffer());
      confirmed = response.headers.get('ETag')?.replaceAll('"', '') || '';
    } else {
      if (response.status !== 404) await requireOK(response);
      await response.body?.cancel();
    }
    if (!readable(context, signal) || revision !== versions.photo) return;
    if (!known.photo) {
      if (fallbackPhoto) URL.revokeObjectURL(fallbackPhoto);
      fallbackPhoto = blob ? URL.createObjectURL(blob) : '';
      failedPhoto = ''; paint(); changed({photo: confirmed}); return;
    }
    const value = local.photo, bytes = value ? Uint8Array.from(atob(value.slice(pngPrefix.length)), c => c.charCodeAt(0)) : null;
    const same = !remote ? !bytes : bytes && remote.length === bytes.length && remote.every((byte, i) => byte === bytes[i]);
    if (!same) {
      const result = await request(`${path(context.id)}/photo`, bytes ? {
        method: 'PUT', body: bytes, headers: {'Content-Type': 'image/png'}, signal,
      } : {method: 'DELETE', signal});
      if (!readable(context, signal)) return;
      await requireOK(result);
      confirmed = bytes ? (await result.json()).photo : '';
      if (bytes && !/^[a-f0-9]{16}$/.test(confirmed)) throw new Error('The saved profile photo was not confirmed.');
    }
    if (readable(context, signal) && revision === versions.photo) changed({photo: confirmed});
  }
  // Runs are serialized and collect edits made while a prior run waits. Every
  // part reads current server state before writing, including after a lost reply.
  function share(parts = ['name', 'photo']) {
    if (!ready || !session()) return Promise.resolve();
    if (!capable()) {
      status.textContent = 'Saved in this browser. This server does not support shared profiles.';
      sharingError = false; render(); return Promise.resolve();
    }
    if (queued) { parts.forEach(part => queued.parts.add(part)); return queued.promise; }
    const context = {generation, session: session(), id: device()?.id}, wanted = new Set(parts);
    const run = async () => {
      if (queued?.promise === promise) queued = null;
      if (!current(context)) return;
      pending = context; render();
      try {
        const results = await Promise.allSettled(Array.from(wanted, async part => {
          const deadline = settingsRequestDeadline(writeSignal());
          try {
            await (part === 'name' ? shareName : sharePhoto)(context, deadline.signal);
            if (deadline.timedOut) throw new Error('The request timed out; the server copy may have changed.');
          }
          catch (error) {
            if (deadline.timedOut) throw new Error('The request timed out; the server copy may have changed.');
            throw error;
          } finally { deadline.finish(); }
        }));
        if (!current(context)) return;
        const rejected = results.find(result => result.status === 'rejected');
        if (rejected) throw rejected.reason;
        if (sharingError) status.textContent = 'Saved in this browser and shared on this server.';
        sharingError = false;
      } catch (error) {
        if (current(context)) {
          sharingError = true;
          status.textContent = `Saved in this browser, but the profile was not updated on the server: ${error.message}`;
        }
      } finally { if (pending === context) pending = null; if (current(context)) render(); }
    };
    const promise = sharing.then(run);
    sharing = promise;
    queued = {promise, parts: wanted};
    render();
    return promise;
  }
  function close() { pickSerial++; document.querySelector('.profile-viewer')?.click(); }
  function connect() {
    if (!session()) return;
    if (!ready || connected !== session()) {
      connected = session(); ready = true;
      readLocal();
    }
    return share();
  }
  choose.addEventListener('click', () => { if (!choose.disabled) form.querySelector('#profile-photo').click(); });
  form.querySelector('#profile-photo').addEventListener('change', async event => {
    const file = event.target.files[0]; event.target.value = '';
    if (!file || choose.disabled) return;
    const selected = ++pickSerial, context = {generation, session: session()};
    try {
      const data = await prepareProfilePhoto(file);
      if (current(context) && active() && selected === pickSerial) saveLocal('photo', data);
    } catch (error) {
      if (current(context) && active() && selected === pickSerial) status.textContent = error.message;
    }
  });
  name.addEventListener('input', () => saveLocal('name', name.value));
  name.addEventListener('change', () => saveLocal('name', name.value.trim()));
  form.addEventListener('submit', event => event.preventDefault());
  remove.addEventListener('click', () => { if (!remove.disabled) { pickSerial++; saveLocal('photo', ''); } });
  retry.addEventListener('click', () => { void share(); });
  for (const image of [sidebarPhoto, preview]) image.addEventListener('error', () => {
    const photo = shownPhoto();
    if (photo && image.getAttribute('src') === photo && image.complete && !image.naturalWidth) {
      failedPhoto = photo; paint(); status.textContent = 'The saved profile photo could not be displayed.';
    }
  });
  preview.addEventListener('load', render);
  expand.addEventListener('click', () => { if (!expand.disabled) openProfileViewer(shownPhoto(), preview.alt, expand); });
  window.addEventListener('storage', event => {
    if (!ready || !session() || event.storageArea !== localStorage) return;
    const parts = Object.keys(keys).filter(part => event.key === null || event.key === keys[part]);
    if (!parts.length) return;
    pickSerial++; invalidateCrop();
    const loaded = readLocal(parts, true);
    if (loaded.length) void share(loaded);
  });
  render();
  return {open: connect, connect, close, decorate,
    cropBase: () => JSON.stringify({session: session(), generation, name: localStorage.getItem(keys.name), photo: localStorage.getItem(keys.photo)}),
    savePhoto: value => saveLocal('photo', value), notice: text => { status.textContent = text; },
    reset() {
      generation++; ready = false; connected = null; queued = pending = null; sharing = Promise.resolve(); sharingError = false;
      close();
      for (const entry of images.values()) { entry.abort.abort(); if (entry.url) URL.revokeObjectURL(entry.url); }
      images.clear();
      if (fallbackPhoto) URL.revokeObjectURL(fallbackPhoto);
      fallbackPhoto = failedPhoto = '';
      local.name = local.photo = ''; known.name = known.photo = false;
      status.textContent = ''; paint();
    }};
}

async function prepareProfilePhoto(file) {
  if (file.size > 2 * 1024 * 1024) throw new Error('Choose a JPEG or PNG image up to 2 MiB.');
  const bytes = new Uint8Array(await file.arrayBuffer()), header = rasterHeader(bytes);
  if (!header || !header.width || !header.height || header.width * header.height > 16 * 1024 * 1024) {
    throw new Error('Choose a JPEG or PNG image up to 16 megapixels.');
  }
  const bitmap = await createImageBitmap(new Blob([bytes], {type: header.type}));
  try {
    const canvas = document.createElement('canvas'); canvas.width = canvas.height = 128;
    const side = Math.min(bitmap.width, bitmap.height);
    canvas.getContext('2d').drawImage(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side, 0, 0, 128, 128);
    return canvas.toDataURL('image/png');
  } finally { bitmap.close(); }
}
