// The picker grants access to a parent, not permission to replace arbitrary
// files there. A shared marker identifies the archive; origin-private receipts
// identify the particular destination and the files this browser has written.
const FerryExport = (() => {
  const encoder = new TextEncoder();
  const markerName = '.ferry-export-v1';
  const blockSize = 1024 * 1024;
  const conflict = path => new Error(`Conflict at ${path}. Move the conflicting item aside or choose a different parent folder.`);
  const bytesEqual = (a, b) => a.length === b.length && a.every((byte, i) => byte === b[i]);

  async function lookup(dir, name) {
    try { return await dir.getFileHandle(name); }
    catch (error) {
      if (error.name === 'NotFoundError') return null;
      if (error.name === 'TypeMismatchError') throw conflict(name);
      throw error;
    }
  }

  async function directory(parent, name) {
    try { return await parent.getDirectoryHandle(name, {create: true}); }
    catch (error) { if (error.name === 'TypeMismatchError') throw conflict(name); throw error; }
  }

  async function archiveDirectory(parent, id, signal) {
    signal.throwIfAborted();
    const dir = await directory(parent, `Ferry-${id}`);
    const bytes = encoder.encode(`Ferry export v1\n${id}\n`);
    let marker = await lookup(dir, markerName);
    if (!marker) {
      for await (const _ of dir.keys()) throw conflict(dir.name);
      signal.throwIfAborted();
      marker = await dir.getFileHandle(markerName, {create: true});
      const out = await marker.createWritable({mode: 'exclusive'});
      try { await out.write(bytes); await out.close(); }
      catch (error) { await out.abort().catch(() => {}); throw error; }
    }
    const file = await marker.getFile();
    if (file.size !== bytes.length || !bytesEqual(new Uint8Array(await file.arrayBuffer()), bytes)) throw conflict(dir.name);
    return dir;
  }

  async function openJournal() {
    return new Promise((resolve, reject) => {
      const req = indexedDB.open('ferry-web-export', 1);
      req.onupgradeneeded = () => {
        req.result.createObjectStore('destinations', {keyPath: 'id', autoIncrement: true}).createIndex('archive', 'archive');
        req.result.createObjectStore('receipts');
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  }

  function transaction(db, table, mode, operation) {
    return new Promise((resolve, reject) => {
      const tx = db.transaction(table, mode, {durability: mode === 'readwrite' ? 'strict' : 'default'});
      const req = operation(tx.objectStore(table));
      tx.oncomplete = () => resolve(req.result);
      tx.onabort = () => reject(tx.error || new Error('Could not save export progress.'));
    });
  }

  async function receiptsFor(db, archive, dir) {
    const destinations = await transaction(db, 'destinations', 'readonly', s => s.index('archive').getAll(archive));
    let id;
    for (const saved of destinations) {
      if (await dir.isSameEntry(saved.dir)) { id = saved.id; break; }
    }
    if (!id) id = await transaction(db, 'destinations', 'readwrite', s => s.add({archive, dir}));
    return {
      get: path => transaction(db, 'receipts', 'readonly', s => s.get([id, path])),
      put: (path, value) => transaction(db, 'receipts', 'readwrite', s => s.put(value, [id, path])),
    };
  }

  // A bounded content fingerprint for recovering a close that committed just
  // before the tab died, and for detecting local changes before replacement.
  // Hash fixed blocks (not arbitrary fetch chunks); never buffer a whole file.
  class Fingerprint {
    constructor() { this.hashes = []; this.used = 0; }
    async add(bytes) {
      this.block ??= new Uint8Array(blockSize);
      while (bytes.length) {
        const n = Math.min(bytes.length, blockSize - this.used);
        this.block.set(bytes.subarray(0, n), this.used);
        this.used += n;
        bytes = bytes.subarray(n);
        if (this.used === blockSize) await this.flush();
      }
    }
    async flush() {
      this.hashes.push(new Uint8Array(await crypto.subtle.digest('SHA-256', this.block.subarray(0, this.used))));
      this.used = 0;
    }
    async finish() {
      if (this.used) await this.flush();
      const hashes = new Uint8Array(32 * this.hashes.length);
      this.hashes.forEach((hash, i) => hashes.set(hash, 32 * i));
      return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', hashes)), b => b.toString(16).padStart(2, '0')).join('');
    }
  }

  async function fingerprint(file, signal) {
    const proof = new Fingerprint();
    for (let pos = 0; pos < file.size; pos += blockSize) {
      signal.throwIfAborted();
      await proof.add(new Uint8Array(await file.slice(pos, pos + blockSize).arrayBuffer()));
    }
    return proof.finish();
  }

  // A newly created empty file is a reservation, not a receipt (including
  // for a zero-byte attachment). createWritable stages changes until close.
  async function target(dir, path, receipts, signal) {
    const name = path.split('/').pop();
    let handle = await lookup(dir, name);
    let record = await receipts.get(path);
    signal.throwIfAborted();
    if (!handle) {
      handle = await dir.getFileHandle(name, {create: true});
      const file = await handle.getFile();
      if (file.size) throw conflict(path);
      record = {handle, size: 0, modified: file.lastModified, complete: false};
      await receipts.put(path, record);
    } else if (!record || !await handle.isSameEntry(record.handle)) throw conflict(path);

    const file = await handle.getFile();
    const unchanged = file.size === record.size && file.lastModified === record.modified;
    if (record.prepared && file.size === record.prepared.size && (file.size || record.size) &&
        await fingerprint(file, signal) === record.prepared.hash) {
      // Nonempty committed bytes (or a committed truncation) distinguish the
      // published swap from the original reservation. Empty -> empty cannot.
      record = {handle, size: file.size, modified: file.lastModified, hash: record.prepared.hash, complete: true};
      await receipts.put(path, record);
    } else if (record.prepared?.size === 0 && !file.size && !record.size && !record.complete) {
      // The browser may update mtime even on an empty -> empty close. Without
      // its ACK this is still an owned reservation to retry, not a success.
      record = {handle, size: 0, modified: file.lastModified, complete: false};
      await receipts.put(path, record);
    } else if (!unchanged) throw conflict(path);

    async function confirmBase() {
      const current = await lookup(dir, name);
      if (!current || !await current.isSameEntry(handle)) throw conflict(path);
      const before = await current.getFile();
      if (before.size !== file.size || before.lastModified !== file.lastModified ||
          (record.complete && await fingerprint(before, signal) !== record.hash)) throw conflict(path);
    }
    return {file, handle, record, confirmBase, async commit(out, size, hash) {
      await confirmBase();
      await receipts.put(path, {...record, prepared: {size, hash}});
      signal.throwIfAborted();
      await out.close();
      const saved = await handle.getFile();
      if (saved.size !== size) throw new Error(`Size on disk does not match: ${path}`);
      // Once close succeeds, finish its receipt even if the user cancels.
      await receipts.put(path, {handle, size, modified: saved.lastModified, hash, complete: true});
    }};
  }

  function validate(page, after, snapshot, seen) {
    const invalid = () => { throw new Error('Invalid export manifest. No transcript was published.'); };
    if (!page || typeof page.archive_id !== 'string' || !/^[a-f0-9]{32}$/.test(page.archive_id) ||
        typeof page.revision !== 'string' || !/^[A-Za-z0-9_-]+$/.test(page.revision) ||
        !Array.isArray(page.items) || page.items.length > 25 || typeof page.has_more !== 'boolean') invalid();
    if (snapshot && (snapshot.archive_id !== page.archive_id || snapshot.revision !== page.revision)) {
      throw new Error('The archive changed during export. Retry to get the latest transcript.');
    }
    let sequence = after;
    for (const item of page.items) {
      if (!item || typeof item.id !== 'string' || !/^[a-f0-9]{32}$/.test(item.id) || seen.has(item.id) ||
          !Number.isSafeInteger(item.sequence) || item.sequence <= sequence || typeof item.entry !== 'string') invalid();
      seen.add(item.id);
      sequence = item.sequence;
      if (item.file == null) continue;
      const {name, path, size, download_url} = item.file;
      const prefix = `files/${item.id}-`;
      if (typeof name !== 'string' || !name || typeof path !== 'string' || !path.startsWith(prefix) ||
          !Number.isSafeInteger(size) || size < 0 || size > 512 * 1024 * 1024 || download_url !== `/api/v1/files/${item.id}`) invalid();
      const base = path.slice(prefix.length);
      if (!/^[A-Za-z0-9._-]{1,120}$/.test(base) || base.endsWith('.')) invalid();
    }
    if (!Number.isSafeInteger(page.next_cursor) || page.next_cursor !== sequence ||
        (page.has_more && (!page.items.length || page.next_cursor <= after))) invalid();
    return page;
  }

  async function download(item, dir, receipts, get, signal, progress) {
    const {path, size} = item.file;
    const output = await target(dir, path, receipts, signal);
    if (output.record.complete) {
      if (output.file.size !== size) throw conflict(path);
      await output.confirmBase();
      return false;
    }
    signal.throwIfAborted();
    // Construct the endpoint from the validated ID; never follow a redirect
    // or give a manifest-supplied URL a bearer header.
    const response = await get(`/api/v1/files/${item.id}`, signal);
    if (!response.body) throw new Error('Missing download stream.');
    const reader = response.body.getReader();
    let out;
    try {
      out = await output.handle.createWritable({mode: 'exclusive'});
      const proof = new Fingerprint();
      let received = 0;
      for (;;) {
        signal.throwIfAborted();
        const {value, done} = await reader.read();
        if (done) break;
        received += value.byteLength;
        if (received > size) throw new Error('Download exceeds the expected size.');
        await out.write(value);
        await proof.add(value);
        progress(received);
      }
      if (received !== size) throw new Error(`Received ${received} bytes; expected ${size}.`);
      await output.commit(out, size, await proof.finish());
      return true;
    } catch (error) {
      await reader.cancel().catch(() => {});
      await out?.abort().catch(() => {});
      throw error;
    } finally { reader.releaseLock(); }
  }

  function manifest(get, signal) {
    let after = 0, snapshot;
    const seen = new Set();
    async function next(checkSignal = signal) {
      if (checkSignal.aborted) throw new DOMException('Export cancelled.', 'AbortError');
      const params = new URLSearchParams({after, limit: 25});
      if (snapshot) params.set('revision', snapshot.revision);
      const response = await get(`/api/v1/export?${params}`, checkSignal);
      const page = validate(await response.json(), after, snapshot, seen);
      if (checkSignal.aborted) throw new DOMException('Export cancelled.', 'AbortError');
      snapshot ??= {archive_id: page.archive_id, revision: page.revision};
      after = page.next_cursor;
      return page;
    }
    return {next, async verify(checkSignal) {
      const end = await next(checkSignal);
      if (end.items.length || end.has_more) throw new Error('Inconsistent final export page.');
    }};
  }

  async function run(parent, get, signal, report, showBatch) {
    let archive, files, transcript, receipts, writer;
    let offset = 0, saved = 0, skipped = 0;
    const pages = manifest(get, signal), proof = new Fingerprint();
    const totals = () => `${saved} saved · ${skipped} already saved`;
    const db = await openJournal();
    try {
      for (;;) {
        report(`Reading the timeline… ${totals()}`);
        const page = await pages.next();
        signal.throwIfAborted();
        if (!archive) {
          archive = page.archive_id;
          const dir = await archiveDirectory(parent, page.archive_id, signal);
          receipts = await receiptsFor(db, page.archive_id, dir);
          signal.throwIfAborted();
          files = await directory(dir, 'files');
          transcript = await target(dir, 'conversation.txt', receipts, signal);
        }
        signal.throwIfAborted();
        const attachments = page.items.filter(item => item.file);
        const update = showBatch(attachments);
        for (const item of attachments) {
          const {path, size} = item.file;
          report(`Processing ${path} · ${totals()}`);
          update(item, 'Checking');
          let last = -Infinity;
          const progress = bytes => {
            if (bytes !== size && performance.now() - last < 200) return;
            update(item, `Saving · ${bytes} / ${size} bytes`);
            last = performance.now();
          };
          try {
            const downloaded = await download(item, files, receipts, get, signal, progress);
            if (downloaded) saved++; else skipped++;
            update(item, downloaded ? 'Saved' : 'Already saved');
          } catch (error) {
            update(item, 'Stopped');
            throw new Error(`${path}: ${error.message} (${totals()})`);
          }
        }
        const bytes = encoder.encode(page.items.map(item => item.entry).join(''));
        // Don't even open a writable if the previous transcript is identical.
        // On the first difference, preserve its matching prefix in the swap.
        if (!writer && (!transcript.record.complete || transcript.file.size < offset + bytes.length ||
            !bytesEqual(bytes, new Uint8Array(await transcript.file.slice(offset, offset + bytes.length).arrayBuffer())))) {
          writer = await transcript.handle.createWritable({mode: 'exclusive', keepExistingData: offset > 0});
          if (offset) await writer.seek(offset);
        }
        signal.throwIfAborted();
        if (writer) await writer.write(bytes);
        await proof.add(bytes);
        offset += bytes.length;
        if (!page.has_more) break;
      }
      report(`Verifying the transcript… ${totals()}`);
      // A recall/edit may land during the final attachment, even on a
      // one-page archive. Never publish its now-stale snapshot as current.
      await pages.verify();
      signal.throwIfAborted();
      if (!writer && transcript.file.size !== offset) writer = await transcript.handle.createWritable({mode: 'exclusive', keepExistingData: true});
      if (writer) {
        await writer.truncate(offset);
        await transcript.commit(writer, offset, await proof.finish());
        writer = null;
      } else {
        await transcript.confirmBase();
      }
      signal.throwIfAborted();
      return `Export complete: ${totals()}. Transcript: Ferry-${archive}/${transcript.handle.name}`;
    } finally {
      if (writer) await writer.abort().catch(() => {});
      db.close();
    }
  }

  // Only the transcript is assembled locally. Never fetch attachment bytes or
  // mint a ticket while preparing the list, even for a zero-byte attachment.
  async function prepareDownloads(pages, signal) {
    const files = [], maxTranscriptBytes = 32 * 1024 * 1024;
    let parts = [], size = 0;
    for (;;) {
      const page = await bounded(signal, s => pages.next(s));
      if (parts) {
        const part = new Blob(page.items.map(item => item.entry)); // UTF-8, no newline conversion
        size += part.size;
        if (size <= maxTranscriptBytes) parts.push(part);
        else parts = null; // Keep attachments available without a partial transcript.
      }
      for (const {id, file} of page.items) {
        if (file) files.push({id, name: file.name});
      }
      if (!page.has_more) break;
    }
    await bounded(signal, s => pages.verify(s));
    return {files, transcript: parts && new Blob(parts, {type: 'text/plain;charset=utf-8'})};
  }

  async function ticketFor(file, request, signal) {
    const response = await request(`/api/v1/files/${file.id}/link`, signal, 'POST');
    const {url} = await response.json();
    if (typeof url !== 'string' || !/^\/api\/v1\/downloads\/[A-Za-z0-9_-]{43}$/.test(url)) throw new Error('Invalid download link.');
    return url;
  }

  async function zipTicket(request, signal) {
    const response = await request('/api/v1/export/zip-link', signal, 'POST');
    const {url, expires_at} = await response.json();
    if (typeof url !== 'string' || !/^\/api\/v1\/export\/downloads\/[A-Za-z0-9_-]{43}$/.test(url) ||
        typeof expires_at !== 'string' || !/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d)$/.test(expires_at) ||
        !Number.isFinite(Date.parse(expires_at))) throw new Error('Invalid ZIP ticket.');
    return new URL(url, location.origin).href;
  }

  function downloadLink(url, name) {
    const link = document.createElement('a');
    link.href = url;
    link.download = name;
    link.textContent = `Download ${name}`;
    return link;
  }

  function handOff(link) {
    document.body.append(link);
    try { link.click(); } finally { link.remove(); }
  }

  function delay(ms, signal) {
    return new Promise((resolve, reject) => {
      const stop = () => { clearTimeout(timer); reject(new Error('Queue stopped.')); };
      const timer = setTimeout(() => { signal.removeEventListener('abort', stop); resolve(); }, ms);
      if (signal.aborted) stop(); else signal.addEventListener('abort', stop, {once: true});
    });
  }

  // Bound the request *and* its JSON body. Cancelling a wait never cancels a
  // browser-managed download or implies that its bytes didn't reach disk.
  async function bounded(signal, operation) {
    const controller = new AbortController(), abort = () => controller.abort();
    if (signal.aborted) abort(); else signal.addEventListener('abort', abort, {once: true});
    const timer = setTimeout(abort, 15000);
    try { return await operation(controller.signal); }
    catch (error) { if (controller.signal.aborted && !signal.aborted) throw new Error('Request timed out.'); throw error; }
    finally { clearTimeout(timer); signal.removeEventListener('abort', abort); }
  }

  async function waitForTransfer(url, request, signal, current) {
    const since = performance.now();
    // The status request is the gate. A delay merely spaces out polls on an
    // unfinished transfer; it must never authorize another download.
    for (let interval = 500; !signal.aborted && current(); interval = Math.min(3000, interval * 1.5)) {
      const {state} = await bounded(signal, async s => (await request(`${url}/status`, s)).json());
      if (state === 'sent' || state === 'failed') return state;
      if (state !== 'pending' && state !== 'streaming') throw new Error('Unrecognized transfer status.');
      const elapsed = performance.now() - since;
      if (state === 'pending' && elapsed >= 12000) return state;
      if (elapsed >= 45 * 60 * 1000) throw new Error('Timed out waiting for the transfer. It may still finish.');
      await delay(interval, signal);
    }
    throw new Error('Queue stopped.');
  }

  function manager({session, request}) {
    const start = document.querySelector('#export-start'), cancel = document.querySelector('#export-cancel');
    const status = document.querySelector('#export-status');
    const zip = document.querySelector('#export-zip'), zipStatus = document.querySelector('#export-zip-status');
    const batch = document.querySelector('#export-batch'), queue = document.querySelector('#export-queue');
    const prepare = document.querySelector('#export-prepare'), downloads = document.querySelector('#export-downloads');
    const transcript = document.querySelector('#export-transcript'), files = document.querySelector('#export-files');
    const more = document.querySelector('#export-more');
    const all = document.querySelector('#export-all'), stopQueue = document.querySelector('#export-stop');
    const individual = document.querySelector('#export-individual'), bulk = document.querySelector('#export-bulk');
    const footer = document.querySelector('#export-footer'), folderActions = document.querySelector('#export-folder-actions');
    function showBatch(items) {
      const rows = new Map();
      queue.replaceChildren();
      batch.hidden = !items.length;
      for (const item of items) {
        const li = document.createElement('li'), state = document.createElement('small');
        state.textContent = 'Queued';
        li.append(`${item.file.name} — `, state);
        queue.append(li);
        rows.set(item, state);
      }
      return (item, text) => { rows.get(item).textContent = text; };
    }
    let active = null;
    const supported = window.isSecureContext && typeof window.showDirectoryPicker === 'function' &&
      typeof navigator.locks?.request === 'function' && typeof AbortSignal.prototype.throwIfAborted === 'function' &&
      'indexedDB' in window && !!crypto.subtle;
    document.querySelector('#export-folder').hidden = start.hidden = start.disabled = !supported;
    document.querySelector('#export-folder-tip').hidden = !supported;

    function begin(method) {
      const identity = session();
      if (!identity || identity.aborted || active || document.hidden) return null;
      const controller = new AbortController();
      active = {controller, signal: controller.signal, identity, method};
      identity.addEventListener('abort', stop, {once: true});
      zipStatus.replaceChildren(); // Discard any unused manual link.
      start.disabled = prepare.disabled = true;
      if (method === 'zip') {
        zip.setAttribute('aria-disabled', 'true'); // Keep keyboard focus; active guards repeated clicks.
        return active;
      }
      zip.disabled = true;
      const browser = method === 'separate';
      const transferFocus = document.activeElement === (browser ? prepare : start);
      // Only one job can run. Keep its live feedback and cancel control in the
      // method that owns it, including while the picker/manifest is pending.
      (browser ? footer : folderActions).append(cancel);
      (browser ? prepare : folderActions).after(status);
      footer.hidden = !browser;
      cancel.textContent = browser ? 'Cancel preparation' : 'Cancel export';
      prepare.hidden = browser;
      cancel.hidden = false;
      if (transferFocus) cancel.focus({preventScroll: true});
      showBatch([]);
      return active;
    }
    function finish(job, lostButtonFocus = false) {
      if (active !== job) return;
      job.abortQueue?.();
      job.controller.abort();
      job.identity.removeEventListener('abort', stop);
      active = null;
      start.disabled = !supported;
      prepare.disabled = zip.disabled = false;
      zip.removeAttribute('aria-disabled');
      if (job.method === 'zip') return;
      if (job.url) URL.revokeObjectURL(job.url);
      const transferFocus = document.activeElement === cancel || downloads.contains(document.activeElement) ||
        (lostButtonFocus && document.activeElement === document.body);
      const browser = job.method === 'separate';
      if (browser) prepare.after(status);
      downloads.hidden = true;
      files.replaceChildren();
      transcript.onclick = more.onclick = all.onclick = stopQueue.onclick = null;
      prepare.hidden = false;
      footer.hidden = cancel.hidden = true;
      if (transferFocus && !document.hidden) (browser ? prepare : start).focus();
    }
    function stop() {
      zipStatus.replaceChildren();
      if (!active) return;
      if (active.method === 'zip') return finish(active);
      if (active.method === 'folder') return active.controller.abort(); // Let the writer unwind before releasing the lock.
      const summary = active.queueSummary?.();
      finish(active);
      status.textContent = summary ? `Download list closed. ${summary} Requests already handed to your browser may still finish. Check its downloads before starting over.` : 'Download list closed.';
    }
    function reset() { stop(); showBatch([]); status.textContent = ''; start.textContent = 'Choose folder and export'; }
    cancel.addEventListener('click', stop);
    document.addEventListener('visibilitychange', () => { if (document.hidden) stop(); });
    window.addEventListener('pagehide', stop);
    zip.addEventListener('keydown', event => {
      if (event.repeat && event.key === 'Enter') event.preventDefault();
    });
    zip.addEventListener('click', async event => {
      if (event.detail > 1) return;
      const job = begin('zip');
      if (!job) return;
      const current = () => !job.signal.aborted && !document.hidden && session() === job.identity;
      zipStatus.textContent = 'Requesting ZIP…';
      try {
        const url = await bounded(job.signal, signal => zipTicket(request, signal));
        if (!current()) return;
        // No authenticated fetch of the archive itself. Let the download manager
        // stream it and use the attachment filename supplied by the server.
        const link = document.createElement('a');
        link.href = url;
        link.download = '';
        link.referrerPolicy = 'no-referrer';
        link.textContent = 'Download this ZIP';
        document.body.append(link);
        let handedOff;
        try { handedOff = link.dispatchEvent(new MouseEvent('click', {bubbles: true, cancelable: true, view: window})); }
        catch { handedOff = false; } // A denied synthetic click can still allow a user-activated link.
        finally { link.remove(); }
        if (!current()) return;
        if (handedOff) {
          zipStatus.textContent = 'ZIP requested. Check your browser’s downloads.';
        } else {
          // Only offer a second gesture when the first navigation was cancelled,
          // never on a timer or merely because the browser hasn't reported a save.
          zipStatus.replaceChildren('Download blocked. ', link);
          link.addEventListener('click', e => {
            if (!zipStatus.contains(link) || session() !== job.identity || job.identity.aborted || document.hidden) return e.preventDefault();
            zipStatus.textContent = 'ZIP requested. Check your browser’s downloads.';
          });
        }
      } catch {
        if (current()) zipStatus.textContent = 'ZIP unavailable. Try Separate files below, or check for a server update.';
      } finally { finish(job); }
    });
    start.addEventListener('click', async () => {
      const job = supported && begin('folder');
      if (!job) return;
      const {identity, signal} = job;
      status.textContent = 'Choose the parent folder.';
      const report = text => { if (!signal.aborted) status.textContent = text; };
      try {
        // Invoke the picker directly in the click (transient user activation).
        const parent = await window.showDirectoryPicker({id: 'ferry-export', mode: 'readwrite'});
        signal.throwIfAborted();
        const result = await navigator.locks.request('ferry-web-export', {ifAvailable: true}, lock => {
          if (!lock) throw new Error('Another Ferry tab is exporting. Wait for it to finish.');
          return run(parent, request, signal, report, showBatch);
        });
        signal.throwIfAborted();
        report(result);
        start.textContent = 'Update export';
      } catch (error) {
        if (!identity.aborted) {
          status.textContent = signal.aborted || error.name === 'AbortError' ? 'Export cancelled. Retry in the same parent folder to continue.' : `Export stopped: ${error.message}`;
          start.textContent = 'Retry export';
        }
      } finally { finish(job); }
    });
    // Keep just the current ticket, even while paused. Resuming observes it;
    // it must not hand it off twice or advance based on a timer or click.
    function configureQueue(job, list, pages, current, discard) {
      let sent = 0, transcriptRequested = false, ticket = null, attempt = null, started = false;
      const count = list.files.length;
      const summary = () => `${transcriptRequested ? 'Transcript requested. ' : ''}Confirmed: ${sent} of ${count} attachments sent by the server.`;
      const progress = file => `Attachment ${sent + 1} of ${count}: ${file.name}`;
      job.queueSummary = () => started && summary();
      job.abortQueue = () => { attempt?.abort(); attempt = null; };
      function pause(reason, action) {
        job.abortQueue();
        const transferFocus = document.activeElement === stopQueue;
        stopQueue.hidden = true;
        all.hidden = false;
        all.textContent = action;
        if (transferFocus) all.focus();
        status.textContent = `${reason} ${summary()} Check your browser’s downloads; Ferry cannot verify saved files.`;
      }
      individual.disabled = all.hidden = false;
      stopQueue.hidden = true;
      all.disabled = !job.url && !count;
      all.textContent = job.url ? 'Download all separately' : 'Download attachments only';
      stopQueue.onclick = () => {
        if (!attempt) return;
        pause(`Queue stopped.${ticket ? ` ${progress(list.files[sent])} may still finish.` : ''}`, 'Resume queue');
      };
      all.onclick = async () => {
        if (!current() || attempt || all.disabled) return;
        started = true;
        attempt = new AbortController();
        const {signal} = attempt;
        const live = () => !signal.aborted && current();
        const transferFocus = document.activeElement === all;
        bulk.append(status);
        all.hidden = individual.disabled = true;
        stopQueue.hidden = false;
        if (transferFocus) stopQueue.focus();
        async function verify() {
          try { await bounded(signal, s => pages.verify(s)); }
          catch (error) { if (live()) discard(error); return false; }
          return live();
        }
        try {
          // Clear any previous manual link before a revision check or retry.
          status.textContent = `Checking the download list… ${summary()}`;
          if (job.url && !transcriptRequested) {
            if (!await verify()) return;
            handOff(downloadLink(job.url, 'conversation.txt'));
            transcriptRequested = true;
          }
          while (sent < count) {
            const file = list.files[sent];
            status.textContent = `${progress(file)} · ${summary()}`;
            if (!await verify()) return;
            if (!ticket) {
              const url = await bounded(signal, s => ticketFor(file, request, s));
              if (!live()) return;
              ticket = url;
              handOff(downloadLink(url, file.name));
            }
            const state = await waitForTransfer(ticket, request, signal, current);
            if (!live()) return;
            if (state === 'sent') { sent++; ticket = null; continue; }
            if (state === 'failed') {
              ticket = null; // Only the user's explicit retry can mint a replacement.
              pause(`${progress(file)}: transfer failed. There may be a partial download.`, 'Retry current attachment');
            } else if (await verify()) {
              pause(`${progress(file)}: no full transfer confirmed. Allow multiple downloads from this site.`, 'Check transfer & continue');
              // A real link for browsers requiring a user gesture. Same ticket;
              // Ferry still checks the file and issuing device on redemption.
              status.append(' If it is missing, use ', downloadLink(ticket, file.name), ', then check the transfer to continue.');
            }
            return;
          }
          job.abortQueue();
          if (document.activeElement === stopQueue) document.querySelector('#export-bulk-title').focus();
          stopQueue.hidden = true;
          individual.disabled = false;
          all.disabled = true;
          status.textContent = `Queue finished. ${summary()} Check your browser’s downloads to see what was saved.`;
        } catch (error) {
          if (live()) {
            const item = list.files[sent] ? `${progress(list.files[sent])}: ` : '';
            pause(`${item}${error.message}${ticket ? ' Transfer outcome unknown. If the ticket expired, close the list and choose only missing files.' : ''}`,
              ticket ? 'Check transfer & continue' : 'Retry current download');
          }
        }
      };
    }
    prepare.addEventListener('click', async () => {
      const job = begin('separate');
      if (!job) return;
      const {signal} = job, pages = manifest(request, signal);
      const current = () => !signal.aborted && !document.hidden && session() === job.identity;
      function discard(error, lostButtonFocus) {
        if (!current()) return;
        const summary = job.queueSummary?.();
        finish(job, lostButtonFocus);
        status.textContent = `Downloads unavailable: ${error.message} ${summary ? summary + ' Check your browser’s downloads before starting over.' : 'Prepare the list again.'}`;
      }
      async function downloadOne(button, file) {
        if (!current() || individual.disabled) return;
        const allDisabled = all.disabled, transferFocus = document.activeElement === button;
        button.after(status); // Any manual handoff link follows the file the user chose.
        individual.disabled = all.disabled = true;
        const name = file?.name ?? 'conversation.txt';
        status.textContent = `Requesting ${name}…`;
        // A prepared list can sit open across edits, recalls or revocation.
        try { await bounded(signal, s => pages.verify(s)); } catch (error) { discard(error, transferFocus); return; }
        try {
          if (!current()) return;
          const url = file ? await bounded(signal, s => ticketFor(file, request, s)) : job.url;
          if (!current()) return;
          const link = downloadLink(url, name);
          if (navigator.userActivation?.isActive) {
            handOff(link);
            status.textContent = `Download requested: ${name}. Check your browser’s downloads.`;
          } else {
            // A slow revision check/ticket can outlive the click. Don't ask
            // the browser to allow automatic downloads; offer a real link.
            status.replaceChildren('Ready: ', link, '. If the link expires, choose the file again.');
          }
        } catch (error) {
          if (current()) status.textContent = `Could not request ${name}: ${error.message} Try again.`;
        } finally {
          if (current()) {
            individual.disabled = false; all.disabled = allDisabled;
            if (transferFocus && document.activeElement === document.body) button.focus({preventScroll: true});
          }
        }
      }
      status.textContent = 'Reading the timeline for browser downloads…';
      try {
        const list = await prepareDownloads(pages, signal);
        if (!current()) return;
        if (list.transcript) job.url = URL.createObjectURL(list.transcript);
        transcript.disabled = !job.url;
        transcript.textContent = job.url ? 'Download conversation.txt' : 'Transcript exceeds 32 MiB. Use ferry-export for the transcript.';
        configureQueue(job, list, pages, current, discard);
        transcript.onclick = () => downloadOne(transcript);
        function showMore() {
          const offset = files.childElementCount;
          for (const file of list.files.slice(offset, offset + 50)) {
            const li = document.createElement('li'), button = document.createElement('button');
            button.type = 'button';
            button.className = 'secondary';
            button.textContent = `Download ${file.name}`;
            button.onclick = () => downloadOne(button, file);
            li.append(button);
            files.append(li);
          }
          more.hidden = files.childElementCount >= list.files.length;
        }
        more.onclick = showMore;
        showMore();
        bulk.append(status);
        downloads.hidden = false;
        cancel.textContent = 'Close download list';
        if (document.activeElement === cancel) document.querySelector('#export-bulk-title').focus();
        status.textContent = `${list.files.length} attachment${list.files.length === 1 ? '' : 's'}. ${job.url ? 'Transcript ready.' : 'Only attachments are available here; the transcript exceeds 32 MiB.'}`;
      } catch (error) { discard(error); }
    });
    return {stop, reset};
  }
  return {manager};
})();
