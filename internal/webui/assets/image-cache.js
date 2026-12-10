// Persistent, same-origin thumbnails. The authenticated device is a namespace;
// neither bearer tokens nor originals are stored here. Disk eviction is separate
// from the object URLs owned by rendered rows.
function createImagePreviewCache({request, session, invalidated = () => {}, resident = () => [], expired = () => {}, report = () => {}, clock = Date.now,
  storage = createImagePreviewStorage()}) {
  const lifetime = 60 * 24 * 60 * 60 * 1000, maxBytes = 384 * 1024;
  const idPattern = /^[a-f0-9]{32}$/;
  let device = null, capable = false, generation = 0, ready = false, checked = 0, pending = null;
  let dead = new Set(), validated = new Set(), deadlines = new Map(), channel = null, warned = false;
  const warning = () => { if (!warned) { warned = true; report('Image previews could not be saved in this browser. They may need to load again.'); } };
  const live = (g, identity) => generation === g && identity === session() && !identity?.aborted;
  function healthy(record) {
    const now = clock();
    return typeof record?.device === 'string' && idPattern.test(record.id) && record.blob instanceof Blob &&
      record.blob.type === 'image/jpeg' && record.blob.size > 0 && record.blob.size <= maxBytes &&
      Number.isFinite(record.saved) && record.saved <= now + 60000 && Number.isFinite(record.expires) &&
      record.expires > now && record.expires <= record.saved + lifetime;
  }
  const usable = record => record?.device === device && healthy(record);
  const remember = record => { deadlines.set(record.id,{saved:record.saved,expires:record.expires}); return record.blob; };
  async function records() {
    try { return await storage.list(); }
    catch { warning(); return []; }
  }
  async function erase(ids, scope = device) {
    try { await storage.remove(ids.map(id => scope + ':' + id)); }
    catch { warning(); }
  }
  function forget(ids, broadcast = true) {
    ids = (Array.isArray(ids) ? ids : [ids]).filter(id => idPattern.test(id) && !dead.has(id));
    for (const id of ids) { dead.add(id); validated.delete(id); deadlines.delete(id); }
    if (device) void erase(ids);
    if (broadcast && channel && ids.length) channel.postMessage({device, ids});
  }
  function connect(id, enabled) {
    generation++; pending = null; ready = false; checked = 0; dead = new Set();
    device = id; capable = enabled; warned = false; validated = new Set(); deadlines = new Map();
    const g = generation;
    void (async () => {
      const all = await records();
      if (generation !== g) return;
      try { await storage.remove(all.filter(e => !healthy(e) || !capable && e.device === device).map(e => e.key)); }
      catch { warning(); }
    })();
    channel?.close(); channel = null;
    if (typeof BroadcastChannel !== 'undefined') {
      channel = new BroadcastChannel('ferry-image-previews-v1');
      channel.onmessage = event => {
        const data = event.data;
        if (data?.device === device && Array.isArray(data.ids)) {
          const ids = data.ids.filter(id => typeof id === 'string' && idPattern.test(id));
          forget(ids, false); invalidated(ids);
        }
      };
    }
  }
  function pause() { generation++; validated = new Set(); ready = false; checked = 0; pending = null; }
  async function retire() {
    const previous = device;
    pause(); deadlines.clear(); device = null; capable = false; channel?.close(); channel = null;
    const all = await records();
    try { await storage.remove(all.filter(e => e.device === previous).map(e => e.key)); }
    catch { warning(); }
  }
  async function reconcile(force = false) {
    if (!device || !capable) return;
    if (pending) return pending;
    if (!force && ready && clock() - checked < 60000 && clock() >= checked) return;
    const g = generation, identity = session(), scope = device;
    if (!identity || identity.aborted) throw new DOMException('No current image session.', 'AbortError');
    const current = () => live(g, identity) && device === scope;
    ready = false; validated = new Set();
    const operation = (async () => {
      const all = await records();
      if (!current()) throw new DOMException('Image session changed.', 'AbortError');
      // Disk eviction and quota failures cannot hide a still-displayed image
      // from deletion checks. Expiration releases UI previews without deleting
      // their live messages or turning a cache miss into an original download.
      const active = new Set(resident().filter(id => idPattern.test(id) && !dead.has(id)));
      const elapsed = [];
      for (const [id, deadline] of deadlines) {
        if (!active.has(id)) { deadlines.delete(id); continue; }
        if (deadline.expires <= clock() || deadline.saved > clock() + 60000) {
          elapsed.push(id); deadlines.delete(id);
        }
      }
      if (elapsed.length) expired(elapsed);
      const stale = all.filter(e => !healthy(e) || e.device === scope && dead.has(e.id));
      try { await storage.remove(stale.map(e => e.key)); } catch { warning(); }
      const ids = [...new Set([...all.filter(e => usable(e) && !dead.has(e.id)).map(e => e.id), ...active])];
      for (let offset = 0; offset < ids.length; offset += 256) {
        const batch = ids.slice(offset, offset + 256);
        const response = await request('/api/v1/image-previews/validate', {
          method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify({ids:batch}),
          cache:'no-store', signal:identity,
        });
        identity.throwIfAborted();
        if (!current()) throw new DOMException('Image session changed.', 'AbortError');
        if (!response.ok) throw new Error('Could not check saved image previews.');
        const payload = await response.json();
        if (!Array.isArray(payload?.valid_ids) || payload.valid_ids.some(id => !batch.includes(id)) ||
            new Set(payload.valid_ids).size !== payload.valid_ids.length) throw new Error('Invalid image preview validation.');
        if (!current()) throw new DOMException('Image session changed.', 'AbortError');
        const valid = new Set(payload.valid_ids), removed = batch.filter(id => !valid.has(id));
        for (const id of valid) if (!dead.has(id)) validated.add(id);
        forget(removed);
        await erase(removed, scope);
        if (!current()) throw new DOMException('Image session changed.', 'AbortError');
        invalidated(removed);
      }
      if (!current()) throw new DOMException('Image session changed.', 'AbortError');
      ready = true; checked = clock();
    })();
    pending = operation;
    try { await operation; } finally { if (pending === operation) pending = null; }
  }
  async function read(message, signal) {
    const g = generation, identity = session(), scope = device, id = message.id;
    if (!capable) throw new Error('Update the server to load lightweight image previews.');
    if (!idPattern.test(id)) throw new Error('Invalid image ID.');
    await reconcile();
    signal.throwIfAborted();
    const current = () => live(g,identity) && device === scope && !dead.has(id) && !signal.aborted;
    if (!current()) throw new DOMException('Image is no longer available.', 'AbortError');
    let record;
    try { record = await storage.get(scope + ':' + id); } catch { warning(); }
    signal.throwIfAborted();
    if (!current()) throw new DOMException('Image is no longer available.', 'AbortError');
    if (usable(record)) {
      // Another tab may commit a record after reconciliation's inventory snapshot.
      // The global ready flag never grants that unseen ID a right to be displayed.
      if (!validated.has(id)) {
        const response = await request('/api/v1/image-previews/validate', {
          method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify({ids:[id]}),
          cache:'no-store', signal,
        });
        signal.throwIfAborted();
        if (!current()) throw new DOMException('Image changed.', 'AbortError');
        if (!response.ok) throw new Error('Could not check saved image preview.');
        const payload = await response.json();
        if (!Array.isArray(payload?.valid_ids) || payload.valid_ids.length > 1 ||
            payload.valid_ids.some(value => value !== id)) throw new Error('Invalid image preview validation.');
        if (!current()) throw new DOMException('Image changed.', 'AbortError');
        if (!payload.valid_ids.length) {
          forget(id); await erase([id],scope); invalidated([id]);
          throw new DOMException('Image is no longer available.', 'AbortError');
        }
        validated.add(id);
      }
      return remember(record);
    }
    if (record) await erase([id],scope);
    const response = await request(message.file.download_url + '/thumbnail', {cache:'no-store',signal});
    signal.throwIfAborted();
    if (!current()) { await response.body?.cancel(); throw new DOMException('Image changed.', 'AbortError'); }
    const type = response.headers.get('Content-Type')?.split(';')[0].trim().toLowerCase();
    if (response.status !== 200 || type !== 'image/jpeg') {
      await response.body?.cancel();
      // A thumbnail 404 can mean an unsupported decoder, not a deleted original.
      if (response.status === 404) await erase([id],scope);
      throw new Error('Thumbnail unavailable. Open the image or download the original.');
    }
    const remaining = Number(response.headers.get('X-Ferry-Preview-Max-Age'));
    const expiresAt = Date.parse(response.headers.get('X-Ferry-Preview-Expires-At'));
    if (!Number.isFinite(remaining) || remaining <= 0 || remaining > lifetime/1000 || !Number.isFinite(expiresAt)) {
      await response.body?.cancel(); throw new Error('Invalid thumbnail expiration.');
    }
    const blob = await boundedPreviewBlob(response, maxBytes);
    const header = rasterHeader(new Uint8Array(await blob.slice(0,65536).arrayBuffer()));
    if (!header || header.type !== 'image/jpeg' || header.width < 1 || header.height < 1 ||
        header.width > 512 || header.height > 512) throw new Error('Invalid thumbnail dimensions.');
    signal.throwIfAborted();
    if (!current()) throw new DOMException('Image changed.', 'AbortError');
    const saved = clock();
    record = {key:scope + ':' + id, device:scope, id, saved, expires:saved + remaining*1000, blob};
    try {
      await storage.put(record);
      // A recall/session change may have won while IndexedDB committed.
      if (!current()) await erase([id],scope);
    } catch { warning(); }
    signal.throwIfAborted();
    if (!current()) throw new DOMException('Image changed.', 'AbortError');
    validated.add(id);
    return remember(record);
  }
  return {connect, pause, retire, reconcile, read, forget, get capable() { return capable; }};
}

function createImagePreviewStorage() {
  let opening;
  function database() {
    if (opening) return opening;
    opening = new Promise((resolve,reject) => {
      if (typeof indexedDB === 'undefined') return reject(new Error('IndexedDB unavailable.'));
      const open = indexedDB.open('ferry-image-previews-v1',1);
      const timeout = setTimeout(() => reject(new Error('Image cache unavailable.')),3000);
      open.onupgradeneeded = () => open.result.createObjectStore('previews',{keyPath:'key'});
      open.onsuccess = () => { clearTimeout(timeout); open.result.onversionchange = () => open.result.close(); resolve(open.result); };
      open.onerror = () => { clearTimeout(timeout); reject(open.error); };
      open.onblocked = () => { clearTimeout(timeout); reject(new Error('Image cache blocked.')); };
    });
    return opening;
  }
  async function transaction(mode, work) {
    const db = await database();
    return new Promise((resolve,reject) => {
      const tx = db.transaction('previews',mode), store = tx.objectStore('previews');
      let value;
      tx.oncomplete = () => resolve(value);
      tx.onerror = tx.onabort = () => reject(tx.error || new Error('Image cache transaction failed.'));
      work(store, result => { value = result; });
    });
  }
  return {
    list: () => transaction('readonly',(store,set) => { store.getAll().onsuccess = e => set(e.target.result); }),
    get: key => transaction('readonly',(store,set) => { store.get(key).onsuccess = e => set(e.target.result); }),
    remove: keys => transaction('readwrite',store => { for (const key of keys) store.delete(key); }),
    put: record => transaction('readwrite',store => {
      store.getAll().onsuccess = e => {
        const entries = e.target.result.filter(item => item.key !== record.key).sort((a,b) => a.saved-b.saved);
        let bytes = entries.reduce((sum,item) => sum+(item.blob?.size || 0),record.blob.size), count = entries.length+1;
        for (const item of entries) {
          if (item.expires > Date.now() && bytes <= 128*1024*1024 && count <= 1024) continue;
          store.delete(item.key); bytes -= item.blob?.size || 0; count--;
        }
        store.put(record);
      };
    }),
  };
}
